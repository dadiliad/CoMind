package com.comind.agent;

import org.telegram.messenger.AndroidUtilities;

import java.util.concurrent.CopyOnWriteArrayList;

/** Tells an open Assistant chat that its messages changed (e.g. a scheduled task posted a result). */
final class AssistantChatEvents {

    private static final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    private AssistantChatEvents() {
    }

    static void add(Runnable r) {
        listeners.add(r);
    }

    static void remove(Runnable r) {
        listeners.remove(r);
    }

    static void changed() {
        AndroidUtilities.runOnUIThread(() -> {
            for (Runnable r : listeners) {
                r.run();
            }
        });
    }
}
