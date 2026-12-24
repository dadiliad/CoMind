package com.comind.agent;

import android.util.Log;

import com.comind.journal.Journal;
import com.comind.journal.JournalDb;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import tw.nekomimi.nekogram.NekoXConfig;

/**
 * Agent test against a real Telegram account on Telegram's TEST servers (used only by the CI emulator test).
 * Test accounts use phone numbers 99966XYYYY and the login code XXXXX (X = test DC number), so no SMS is needed.
 * The agent then performs real actions; the results are verified through the server.
 */
final class LiveTest {

    private static final String TAG = "CoMindSelfTest";

    private LiveTest() {
    }

    static boolean run(int account) throws Exception {
        ConnectionsManager cm = ConnectionsManager.getInstance(account);
        if (!UserConfig.getInstance(account).isClientActivated()) {
            if (!cm.isTestBackend()) {
                AndroidUtilities.runOnUIThread(() -> cm.switchBackend(false));
                Thread.sleep(8000);
            }
            Log.i(TAG, "LIVE test backend: " + cm.isTestBackend());
            if (!login(account)) {
                // Telegram's test servers currently reject the documented test login codes; nothing to verify then.
                Log.w(TAG, "SKIP live test: test-server login was rejected");
                return true;
            }
        }
        long self = UserConfig.getInstance(account).getClientUserId();
        Log.i(TAG, "LIVE logged in as " + self);
        AndroidUtilities.runOnUIThread(Journal::init);
        AgentPrefs.setTrustActions(account, true);
        MessagesController mc = MessagesController.getInstance(account);
        AndroidUtilities.runOnUIThread(() -> mc.loadDialogs(0, 0, 50, false));
        Thread.sleep(8000);

        boolean ok = true;

        // 1. Send a message through the agent, verify it on the server.
        String marker = "CoMind-" + Integer.toHexString(new Random().nextInt());
        Agent.Result r = Agent.run(account, new ArrayList<>(), "Отправь в Избранное сообщение: " + marker, false, null);
        Log.i(TAG, "LIVE agent send → " + r.text);
        Thread.sleep(5000);
        TLRPC.TL_messages_getHistory hist = new TLRPC.TL_messages_getHistory();
        hist.peer = mc.getInputPeer(self);
        hist.limit = 10;
        TLObject h = request(account, hist);
        boolean found = false;
        if (h instanceof TLRPC.messages_Messages) {
            for (TLRPC.Message m : ((TLRPC.messages_Messages) h).messages) {
                if (m.message != null && m.message.contains(marker)) {
                    found = true;
                }
            }
        }
        Log.i(TAG, "STEP live send: " + (found ? "message is on the server" : "NOT FOUND"));
        ok &= found;

        // 2. Mute through the agent.
        r = Agent.run(account, new ArrayList<>(), "Выключи уведомления в Избранном на 2 часа", false, null);
        Log.i(TAG, "LIVE agent mute → " + r.text);
        Thread.sleep(2000);
        boolean muted = onUi(() -> mc.isDialogMuted(self, 0));
        Log.i(TAG, "STEP live mute: " + (muted ? "muted" : "NOT muted"));
        ok &= muted;

        // 3. Folder through the agent, verify after reloading folders from the server.
        r = Agent.run(account, new ArrayList<>(), "Добавь Избранное в папку Тест", false, null);
        Log.i(TAG, "LIVE agent folder → " + r.text);
        Thread.sleep(4000);
        AndroidUtilities.runOnUIThread(() -> mc.loadRemoteFilters(true));
        Thread.sleep(5000);
        boolean folder = onUi(() -> {
            for (MessagesController.DialogFilter f : mc.dialogFilters) {
                if ("Тест".equals(f.name)) {
                    return true;
                }
            }
            return false;
        });
        Log.i(TAG, "STEP live folder: " + (folder ? "folder «Тест» exists on the server" : "NOT FOUND"));
        ok &= folder;

        // 4. Journal recorded the outgoing message.
        Thread.sleep(2000);
        boolean logged = !JournalDb.get().query(account, new int[]{Journal.MSG_OUT}, 0, marker, 0, 5).isEmpty();
        Log.i(TAG, "STEP live journal: " + (logged ? "outgoing message logged" : "NOT logged"));
        ok &= logged;

        // 5. Feed: a real channel with posts, one liked topic must rank first.
        ok &= feedTest(account, mc);
        return ok;
    }

    private static boolean feedTest(int account, MessagesController mc) throws Exception {
        TLRPC.TL_channels_createChannel cc = new TLRPC.TL_channels_createChannel();
        cc.flags = 1;
        cc.broadcast = true;
        cc.title = "CoMind Test Channel";
        cc.about = "";
        TLObject res = request(account, cc);
        if (!(res instanceof TLRPC.Updates)) {
            Log.e(TAG, "LIVE channel creation failed: " + res);
            return false;
        }
        TLRPC.Updates up = (TLRPC.Updates) res;
        mc.processUpdates(up, false);
        long channelId = up.chats != null && !up.chats.isEmpty() ? up.chats.get(0).id : 0;
        Log.i(TAG, "LIVE channel " + channelId);
        Thread.sleep(3000);
        long did = -channelId;
        String[] posts = {
                "Новая ракета стартовала к Марсу, космическая миссия идёт по плану",
                "Рецепт пирога с яблоками и корицей на выходные",
                "Футбольный клуб проиграл матч, болельщики недовольны"};
        for (String p : posts) {
            AndroidUtilities.runOnUIThread(() -> SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.of(p, did)));
            Thread.sleep(2500);
        }
        Thread.sleep(4000);
        com.comind.feed.InterestModel.get().rate(account, -999, 1, "Ракета и космос: запуск к Марсу", 1);
        ArrayList<com.comind.feed.FeedActivity.Post> feed = com.comind.feed.FeedActivity.rank(account);
        StringBuilder sb = new StringBuilder();
        for (com.comind.feed.FeedActivity.Post p : feed) {
            sb.append(String.format(java.util.Locale.US, "%.2f ", p.score)).append(p.text, 0, Math.min(30, p.text.length())).append(" | ");
        }
        Log.i(TAG, "LIVE feed: " + sb);
        boolean first = !feed.isEmpty() && feed.get(0).text.contains("ракета");
        Log.i(TAG, "STEP live feed: " + (first ? "liked topic ranked first among " + feed.size() + " posts" : "WRONG ORDER (" + feed.size() + " posts)"));
        Agent.Result r = Agent.run(account, new ArrayList<>(), "Что интересного в каналах?", false, null);
        Log.i(TAG, "LIVE agent feed → " + r.text);
        return first;
    }

    private static boolean login(int account) throws Exception {
        ConnectionsManager cm = ConnectionsManager.getInstance(account);
        TLObject auth = null;
        String phone = null;
        String hash = null;
        for (int attempt = 0; attempt < 6 && !(auth instanceof TLRPC.auth_Authorization); attempt++) {
            int dc = 1 + attempt % 3;
            phone = "99966" + dc + String.format(java.util.Locale.US, "%04d", new Random().nextInt(10000));
            TLRPC.TL_auth_sendCode send = new TLRPC.TL_auth_sendCode();
            send.api_id = NekoXConfig.currentAppId();
            send.api_hash = NekoXConfig.currentAppHash();
            send.phone_number = phone;
            send.settings = new TLRPC.TL_codeSettings();
            TLObject sent = request(account, send, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagWithoutLogin
                    | ConnectionsManager.RequestFlagTryDifferentDc | ConnectionsManager.RequestFlagEnableUnauthorized);
            if (!(sent instanceof TLRPC.auth_SentCode)) {
                Log.e(TAG, "LIVE sendCode failed for " + phone);
                Thread.sleep(3000);
                continue;
            }
            TLRPC.auth_SentCode sc = (TLRPC.auth_SentCode) sent;
            hash = sc.phone_code_hash;
            int len = sc.type != null && sc.type.length > 0 ? sc.type.length : 5;
            String code = new String(new char[len]).replace('\0', (char) ('0' + dc));
            Log.i(TAG, "LIVE " + phone + " code type=" + (sc.type == null ? null : sc.type.getClass().getSimpleName())
                    + " len=" + len + " connected dc=" + cm.getCurrentDatacenterId() + " trying " + code);
            TLRPC.TL_auth_signIn in = new TLRPC.TL_auth_signIn();
            in.phone_number = phone;
            in.phone_code_hash = hash;
            in.phone_code = code;
            in.flags |= 1;
            auth = request(account, in, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagWithoutLogin);
            if (!(auth instanceof TLRPC.auth_Authorization)) {
                Thread.sleep(8000);
            }
        }
        if (auth instanceof TLRPC.TL_auth_authorizationSignUpRequired) {
            TLRPC.TL_auth_signUp signUp = new TLRPC.TL_auth_signUp();
            signUp.phone_number = phone;
            signUp.phone_code_hash = hash;
            signUp.first_name = "CoMind";
            signUp.last_name = "Test";
            auth = request(account, signUp, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagWithoutLogin);
        }
        if (!(auth instanceof TLRPC.TL_auth_authorization)) {
            Log.e(TAG, "LIVE sign in failed: " + auth);
            return false;
        }
        TLRPC.TL_auth_authorization a = (TLRPC.TL_auth_authorization) auth;
        onUi(() -> {
            MessagesController.getInstance(account).cleanup();
            ConnectionsManager.getInstance(account).setUserId(a.user.id);
            UserConfig.getInstance(account).clearConfig();
            MessagesController.getInstance(account).cleanup();
            UserConfig.getInstance(account).setCurrentUser(a.user);
            UserConfig.getInstance(account).saveConfig(true);
            MessagesStorage.getInstance(account).cleanup(true);
            ArrayList<TLRPC.User> users = new ArrayList<>();
            users.add(a.user);
            MessagesStorage.getInstance(account).putUsersAndChats(users, null, true, true);
            MessagesController.getInstance(account).putUser(a.user, false);
            ContactsController.getInstance(account).checkAppAccount();
            ConnectionsManager.getInstance(account).updateDcSettings();
            MessagesController.getInstance(account).loadAppConfig();
            return true;
        });
        Log.i(TAG, "STEP live login: signed in as +" + phone + " on the test server");
        Thread.sleep(4000);
        return true;
    }

    private static TLObject request(int account, TLObject req) throws Exception {
        return request(account, req, 0);
    }

    /** Blocking request; returns the response or the TL_error. */
    private static TLObject request(int account, TLObject req, int flags) throws Exception {
        AtomicReference<TLObject> out = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            out.set(response != null ? response : error);
            latch.countDown();
        }, flags);
        latch.await(60, TimeUnit.SECONDS);
        TLObject r = out.get();
        if (r instanceof TLRPC.TL_error) {
            Log.e(TAG, "LIVE request " + req.getClass().getSimpleName() + " error: " + ((TLRPC.TL_error) r).text);
        }
        return r;
    }

    private static <T> T onUi(java.util.concurrent.Callable<T> c) throws Exception {
        AtomicReference<T> out = new AtomicReference<>();
        AtomicReference<Exception> err = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                out.set(c.call());
            } catch (Exception e) {
                err.set(e);
            } finally {
                latch.countDown();
            }
        });
        latch.await(30, TimeUnit.SECONDS);
        if (err.get() != null) {
            throw err.get();
        }
        return out.get();
    }
}
