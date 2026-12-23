package com.comind.agent;

import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Answers new messages in chats where the user allowed the AI:
 * in draft mode the reply is saved as a draft, in auto mode it is sent.
 * Private chats always; groups only when the user is mentioned or replied to.
 */
public final class AutoResponder implements NotificationCenter.NotificationCenterDelegate {

    private static final long DEBOUNCE_MS = 5000;
    private static final HashMap<Integer, AutoResponder> instances = new HashMap<>();
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    private final int account;
    private final HashMap<Long, Runnable> scheduled = new HashMap<>();
    private final HashMap<Long, ArrayList<Long>> sentTimes = new HashMap<>();

    private AutoResponder(int account) {
        this.account = account;
    }

    /** Starts listening on every logged-in account. Call on the UI thread. */
    public static void init() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.isValidAccount(a) || !UserConfig.getInstance(a).isClientActivated() || instances.containsKey(a)) {
                continue;
            }
            AutoResponder r = new AutoResponder(a);
            instances.put(a, r);
            NotificationCenter.getInstance(a).addObserver(r, NotificationCenter.didReceiveNewMessages);
        }
        TaskScheduler.reschedule();
    }

    @Override
    @SuppressWarnings("unchecked")
    public void didReceivedNotification(int id, int acc, Object... args) {
        if (id != NotificationCenter.didReceiveNewMessages || args.length < 2) {
            return;
        }
        if (args.length > 2 && args[2] instanceof Boolean && (Boolean) args[2]) {
            return; // scheduled messages
        }
        long did = (Long) args[0];
        int mode = AgentPrefs.chatMode(account, did);
        if (mode == AgentPrefs.MODE_OFF || !AgentPrefs.autoRepliesEnabled(account)) {
            return;
        }
        ArrayList<MessageObject> list = (ArrayList<MessageObject>) args[1];
        boolean relevant = false;
        for (MessageObject m : list) {
            if (m.isOut() || m.messageOwner == null) {
                continue;
            }
            if (did > 0 || m.messageOwner.mentioned || (m.replyMessageObject != null && m.replyMessageObject.isOut())) {
                relevant = true;
            }
        }
        if (!relevant) {
            return;
        }
        Runnable old = scheduled.remove(did);
        if (old != null) {
            AndroidUtilities.cancelRunOnUIThread(old);
        }
        Runnable r = () -> {
            scheduled.remove(did);
            worker.execute(() -> respond(did, mode));
        };
        scheduled.put(did, r);
        AndroidUtilities.runOnUIThread(r, DEBOUNCE_MS);
    }

    private boolean underRateLimit(long did) {
        long now = System.currentTimeMillis();
        ArrayList<Long> times = sentTimes.get(did);
        if (times == null) {
            times = new ArrayList<>();
            sentTimes.put(did, times);
        }
        for (java.util.Iterator<Long> it = times.iterator(); it.hasNext(); ) {
            if (now - it.next() > 3600_000L) {
                it.remove();
            }
        }
        return times.size() < AgentPrefs.maxAutoRepliesPerHour(account);
    }

    private void respond(long did, int mode) {
        try {
            if (mode == AgentPrefs.MODE_AUTO && !underRateLimit(did)) {
                return;
            }
            AgentTools tools = new AgentTools(account, true);
            String transcript = tools.readChat(did, 20);
            // Do not answer if the user already answered after the last incoming message.
            String[] lines = transcript.split("\n");
            if (lines.length > 0 && lines[lines.length - 1].contains("] Я: ")) {
                return;
            }
            String reply = Agent.draftReply(account, tools.chatName(did), transcript, AgentPrefs.chatPersona(account, did));
            if (TextUtils.isEmpty(reply)) {
                return;
            }
            if (mode == AgentPrefs.MODE_AUTO) {
                String signed = AgentPrefs.signAutoReplies(account) ? "🤖 " + reply : reply;
                AgentTools.execute(account, new JSONObject().put("type", "send").put("dialog", did).put("text", signed));
                ArrayList<Long> times = sentTimes.get(did);
                if (times != null) {
                    times.add(System.currentTimeMillis());
                }
            } else {
                AgentTools.execute(account, new JSONObject().put("type", "draft").put("dialog", did).put("text", reply));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
