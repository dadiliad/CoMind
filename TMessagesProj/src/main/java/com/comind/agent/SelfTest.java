package com.comind.agent;

import android.util.Log;

import com.comind.ai.LlmEngine;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * End-to-end check of the on-device LLM and the agent loop, used by the CI emulator test.
 * Runs only when a request file was placed (via adb) into the app's own external files dir,
 * which other apps cannot write to; the intent extra alone does nothing.
 * Results go to logcat with the tag "CoMindSelfTest".
 */
public final class SelfTest {

    private static final String TAG = "CoMindSelfTest";
    private static volatile boolean running;

    private SelfTest() {
    }

    public static void maybeRun() {
        File ext = ApplicationLoader.applicationContext.getExternalFilesDir(null);
        if (ext == null) {
            return;
        }
        File req = new File(ext, "comind_selftest.json");
        if (!req.exists() || running) {
            return;
        }
        running = true;
        new Thread(() -> {
            try {
                run(ext, req);
            } catch (Throwable t) {
                Log.e(TAG, "FAIL exception", t);
            } finally {
                //noinspection ResultOfMethodCallIgnored
                req.delete();
                running = false;
            }
        }, "comindSelfTest").start();
    }

    private static void run(File ext, File req) throws Exception {
        JSONObject cfg = new JSONObject(readAll(req));
        String modelId = cfg.optString("model", "qwen2.5-0.5b-q4");
        LlmEngine.ModelInfo model = null;
        for (LlmEngine.ModelInfo m : LlmEngine.MODELS) {
            if (m.id.equals(modelId)) {
                model = m;
            }
        }
        if (model == null) {
            Log.e(TAG, "FAIL unknown model " + modelId);
            return;
        }
        File src = new File(ext, modelId + ".gguf");
        if (src.exists() && !model.isDownloaded()) {
            Log.i(TAG, "copying model " + src.length() + " bytes");
            copy(src, model.file());
        }
        //noinspection ResultOfMethodCallIgnored
        src.delete();
        LlmEngine.setBackend(LlmEngine.BACKEND_LOCAL);
        LlmEngine.setSelectedModelId(modelId);
        String why = LlmEngine.unavailableReason();
        if (why != null) {
            Log.e(TAG, "FAIL model unavailable: " + why);
            return;
        }

        long t0 = System.currentTimeMillis();
        String plain = LlmEngine.chat(Arrays.asList(
                new LlmEngine.Msg("system", "Отвечай одним словом."),
                new LlmEngine.Msg("user", "Столица России?")), false, 16, 0f, null);
        Log.i(TAG, "STEP plain (" + (System.currentTimeMillis() - t0) + " ms): " + plain);

        t0 = System.currentTimeMillis();
        String json = LlmEngine.chat(Arrays.asList(
                new LlmEngine.Msg("system", "Ответь JSON-объектом с полем city."),
                new LlmEngine.Msg("user", "Столица Франции?")), true, 48, 0f, null);
        new JSONObject(json);
        Log.i(TAG, "STEP json (" + (System.currentTimeMillis() - t0) + " ms): " + json);

        // Journal: feed a fake "user went online" update through the real hook, then read it back.
        org.telegram.tgnet.tl.TL_update.TL_updateUserStatus st = new org.telegram.tgnet.tl.TL_update.TL_updateUserStatus();
        st.user_id = 777000;
        st.status = new org.telegram.tgnet.TLRPC.TL_userStatusOnline();
        java.util.ArrayList<org.telegram.tgnet.TLRPC.Update> ups = new java.util.ArrayList<>();
        ups.add(st);
        com.comind.journal.Journal.onUpdates(UserConfig.selectedAccount, ups, null, null);
        Thread.sleep(2500);
        int journalRows = com.comind.journal.JournalDb.get().count(UserConfig.selectedAccount);
        Log.i(TAG, "STEP journal rows: " + journalRows);
        if (journalRows == 0) {
            Log.e(TAG, "FAIL journal is empty");
            return;
        }

        // Call recorder: two seconds of synthetic "call" audio (440 Hz me, 660 Hz the other side), 10 ms chunks.
        java.io.File rec = com.comind.calls.CallRecorder.start("selftest");
        java.nio.ByteBuffer chunk = java.nio.ByteBuffer.allocateDirect(960 * 2);
        for (int n = 0; n < 200; n++) {
            for (int side = 0; side < 2; side++) {
                chunk.clear();
                for (int i = 0; i < 480; i++) {
                    double t = (n * 480 + i) / 48000.0;
                    short v = (short) (8000 * Math.sin(2 * Math.PI * (side == 0 ? 440 : 660) * t));
                    chunk.put((byte) v).put((byte) (v >> 8));
                }
                if (side == 0) {
                    com.comind.calls.CallRecorder.onMic(chunk, 960, 48000, 1);
                } else {
                    com.comind.calls.CallRecorder.onSpeaker(chunk, 960, 48000, 1);
                }
            }
            Thread.sleep(10);
        }
        java.io.File recDone = com.comind.calls.CallRecorder.stop();
        Log.i(TAG, "STEP call recording: " + (recDone != null ? recDone.getAbsolutePath() + " " + recDone.length() + " bytes" : "none (start=" + rec + ")"));
        if (recDone == null || recDone.length() < 1000) {
            Log.e(TAG, "FAIL call recording");
            return;
        }

        // Duration parsing for set_notifications.
        int d1 = AgentTools.parseDuration("2 часа"), d2 = AgentTools.parseDuration("30 минут"),
                d3 = AgentTools.parseDuration("1 день"), d4 = AgentTools.parseDuration("off"), d5 = AgentTools.parseDuration("on");
        Log.i(TAG, "STEP durations: " + d1 + " " + d2 + " " + d3 + " " + d4 + " " + d5);
        if (d1 != 120 || d2 != 30 || d3 != 1440 || d4 != -1 || d5 != 0) {
            Log.e(TAG, "FAIL duration parsing");
            return;
        }

        // Interest model: like a post about space, dislike one about football, check the ranking.
        com.comind.feed.InterestModel im = com.comind.feed.InterestModel.get();
        im.rate(UserConfig.selectedAccount, -1001, 1, "Запуск ракеты к Марсу: новая космическая миссия NASA", 1);
        im.rate(UserConfig.selectedAccount, -1002, 1, "Футбольный матч закончился ничьей, болельщики недовольны", -1);
        com.comind.feed.InterestModel.Profile prof = im.profile(UserConfig.selectedAccount);
        double space = com.comind.feed.InterestModel.score(prof, -1003, "Ракета стартовала к Марсу, миссия идёт по плану");
        double ball = com.comind.feed.InterestModel.score(prof, -1003, "Футбольный клуб купил нового игрока перед матчем");
        Log.i(TAG, "STEP interests: space=" + space + " football=" + ball);
        if (!(space > 0 && ball < 0)) {
            Log.e(TAG, "FAIL interest ranking");
            return;
        }

        org.json.JSONArray requests = cfg.optJSONArray("requests");
        if (requests == null) {
            requests = new org.json.JSONArray().put(cfg.optString("request", "Какие у меня задачи?"));
        }
        for (int i = 0; i < requests.length(); i++) {
            String request = requests.getString(i);
            t0 = System.currentTimeMillis();
            Agent.Result r = Agent.run(UserConfig.selectedAccount, new ArrayList<>(), request, false,
                    status -> Log.i(TAG, "agent status: " + status));
            Log.i(TAG, "STEP agent " + (i + 1) + " (" + (System.currentTimeMillis() - t0) + " ms) «" + request + "» → " + r.text
                    + (r.actions != null ? " actions=" + r.actions : ""));
        }
        Log.i(TAG, "tasks: " + AssistantStore.get().tasks(UserConfig.selectedAccount, false).size());
        // Local actions (work without login): agent mutes a chat by id; a confirmed draft lands in the chat.
        int acc = UserConfig.selectedAccount;
        boolean trust = AgentPrefs.trustActions(acc);
        AgentPrefs.setTrustActions(acc, true);
        Agent.Result mr = Agent.run(acc, new ArrayList<>(), "Выключи уведомления в чате 777000 на 2 часа", false, null);
        AgentPrefs.setTrustActions(acc, trust);
        Thread.sleep(1500);
        java.util.concurrent.atomic.AtomicBoolean muted = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.CountDownLatch ml = new java.util.concurrent.CountDownLatch(1);
        org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {
            muted.set(org.telegram.messenger.MessagesController.getInstance(acc).isDialogMuted(777000, 0));
            ml.countDown();
        });
        ml.await(10, java.util.concurrent.TimeUnit.SECONDS);
        Log.i(TAG, "STEP local mute: " + mr.text + " → muted=" + muted.get());
        AgentTools dt = new AgentTools(acc, false);
        dt.userRequest = "Выключи уведомления в чате 777000 на 2 часа";
        int fixed = dt.durationFor(new JSONObject().put("duration", "777000:2"));
        Log.i(TAG, "STEP duration from request: " + fixed);
        if (fixed != 120) {
            Log.e(TAG, "FAIL duration from request");
            return;
        }
        String draftResult = AgentTools.execute(acc, new JSONObject().put("type", "draft").put("dialog", 777000L).put("text", "черновик от CoMind"));
        Thread.sleep(1000);
        org.telegram.tgnet.TLRPC.DraftMessage draft = org.telegram.messenger.MediaDataController.getInstance(acc).getDraft(777000, 0);
        boolean draftOk = draft != null && draft.message != null && draft.message.contains("CoMind");
        Log.i(TAG, "STEP local draft: " + draftResult + " → " + (draftOk ? "draft saved" : "NO draft"));
        if (!muted.get() || !draftOk) {
            Log.e(TAG, "FAIL local actions");
            return;
        }
        if (cfg.optBoolean("live")) {
            if (!LiveTest.run(UserConfig.selectedAccount)) {
                Log.e(TAG, "FAIL live test");
                return;
            }
        }
        Log.i(TAG, "PASS");
    }

    private static String readAll(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            return new String(b, 0, off, "UTF-8");
        }
    }

    private static void copy(File from, File to) throws Exception {
        File tmp = new File(to.getPath() + ".part");
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
        if (!tmp.renameTo(to)) {
            throw new IllegalStateException("rename failed");
        }
    }
}
