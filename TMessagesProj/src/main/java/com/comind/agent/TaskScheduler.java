package com.comind.agent;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;

import java.util.ArrayList;

/**
 * Runs the assistant's scheduled tasks. One alarm is set for the nearest task; when it fires,
 * every due task runs through the agent and its result is posted to the Assistant chat.
 */
public final class TaskScheduler {

    private static final String CHANNEL = "comind_assistant";

    private TaskScheduler() {
    }

    /** When a new task should first run. */
    static long firstRun(AssistantStore.Task t) {
        long now = System.currentTimeMillis();
        if (t.timeOfDay >= 0 && t.everyMinutes == 0) {
            long at = AgentTools.todayAt(t.timeOfDay);
            return at > now + 30_000 ? at : at + 24L * 3600_000L;
        }
        if (t.everyMinutes > 0) {
            if (t.timeOfDay >= 0) {
                long at = AgentTools.todayAt(t.timeOfDay);
                while (at < now + 30_000) {
                    at += t.everyMinutes * 60_000L;
                }
                return at;
            }
            return now + t.everyMinutes * 60_000L;
        }
        return now + 60_000L;
    }

    /** Next run after a run, or -1 when the task is done. */
    static long nextRun(AssistantStore.Task t) {
        long now = System.currentTimeMillis();
        if (t.everyMinutes > 0) {
            long next = t.nextRun;
            while (next <= now) {
                next += t.everyMinutes * 60_000L;
            }
            return next;
        }
        if (t.timeOfDay >= 0) {
            long next = t.nextRun;
            while (next <= now) {
                next += 24L * 3600_000L;
            }
            return next;
        }
        return -1;
    }

    /** Sets the alarm for the nearest enabled task. Safe to call often. */
    public static void reschedule() {
        Context ctx = ApplicationLoader.applicationContext;
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = pendingIntent(ctx);
        long nearest = Long.MAX_VALUE;
        for (AssistantStore.Task t : AssistantStore.get().tasks(-1, true)) {
            nearest = Math.min(nearest, t.nextRun);
        }
        am.cancel(pi);
        if (nearest == Long.MAX_VALUE) {
            return;
        }
        long at = Math.max(nearest, System.currentTimeMillis() + 5_000);
        try {
            if (Build.VERSION.SDK_INT >= 31 && am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static PendingIntent pendingIntent(Context ctx) {
        Intent i = new Intent(ctx, Receiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getBroadcast(ctx, 7301, i, flags);
    }

    /** Runs all due tasks. Blocking. */
    static void runDue() {
        ApplicationLoader.postInitApplication();
        long now = System.currentTimeMillis();
        ArrayList<AssistantStore.Task> tasks = AssistantStore.get().tasks(-1, true);
        for (AssistantStore.Task t : tasks) {
            if (t.nextRun > now + 15_000) {
                continue;
            }
            if (!UserConfig.isValidAccount(t.account) || !UserConfig.getInstance(t.account).isClientActivated()) {
                continue;
            }
            Agent.Result r = Agent.run(t.account, null, t.instruction, true, null);
            String text = "⏰ Задача #" + t.id + ": " + t.instruction + "\n\n" + r.text;
            AssistantStore.get().addMessage(t.account, AssistantStore.ROLE_ASSISTANT, text,
                    r.actions == null ? null : r.actions.toString(), false);
            notifyResult(t, r);
            long next = nextRun(t);
            AssistantStore.get().updateNextRun(t.id, next < 0 ? t.nextRun : next, next >= 0);
        }
        AssistantChatEvents.changed();
        reschedule();
    }

    private static void notifyResult(AssistantStore.Task t, Agent.Result r) {
        Context ctx = ApplicationLoader.applicationContext;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Ассистент CoMind", NotificationManager.IMPORTANCE_DEFAULT));
        }
        Intent open = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
        if (open != null) {
            open.putExtra("comind_open_assistant", true);
        }
        PendingIntent pi = open == null ? null : PendingIntent.getActivity(ctx, 7302, open,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        String body = r.text == null ? "" : r.text;
        if (r.actions != null) {
            body += "\n(нужно подтверждение в чате «Ассистент»)";
        }
        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle("Ассистент: задача #" + t.id)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true);
        if (pi != null) {
            b.setContentIntent(pi);
        }
        try {
            nm.notify((int) (7400 + t.id), b.build());
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Alarm receiver (declared in the manifest). */
    public static class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            PendingResult pr = goAsync();
            new Thread(() -> {
                try {
                    runDue();
                } catch (Throwable e) {
                    FileLog.e(e);
                } finally {
                    pr.finish();
                }
            }, "comindTasks").start();
        }
    }
}
