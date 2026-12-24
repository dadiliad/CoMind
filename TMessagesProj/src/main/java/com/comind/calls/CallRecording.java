package com.comind.calls;

import com.comind.CoMindConfig;
import com.comind.journal.Journal;

import org.telegram.messenger.UserObject;
import org.telegram.messenger.voip.VoIPService;
import org.telegram.tgnet.TLRPC;

import java.io.File;

/** Starts and stops {@link CallRecorder} from VoIPService call events. */
public final class CallRecording {

    private static long peerId;
    private static int account;

    private CallRecording() {
    }

    /** The call got connected (UI thread). */
    public static void onEstablished(VoIPService service) {
        if (!CoMindConfig.recordCalls() || CallRecorder.isRecording() || service == null) {
            return;
        }
        String name;
        TLRPC.User user = service.getUser();
        if (service.groupCall != null) {
            TLRPC.Chat chat = service.getChat();
            name = chat != null ? chat.title : "group";
            peerId = chat != null ? -chat.id : 0;
        } else {
            name = user != null ? UserObject.getUserName(user) : "call";
            peerId = user != null ? user.id : 0;
        }
        account = service.getAccount();
        File f = CallRecorder.start(name);
        if (f != null) {
            Journal.ai(account, peerId, "Запись звонка началась: " + f.getName());
        }
    }

    /** The call ended or the service is going away. */
    public static void onEnded() {
        if (!CallRecorder.isRecording()) {
            return;
        }
        long ms = CallRecorder.elapsedMs();
        int acc = account;
        long peer = peerId;
        new Thread(() -> {
            File f = CallRecorder.stop();
            Journal.ai(acc, peer, f != null
                    ? "Запись звонка сохранена (" + ms / 1000 + " с): " + f.getAbsolutePath()
                    : "Запись звонка не удалась");
        }, "comindCallRecStop").start();
    }
}
