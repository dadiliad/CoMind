package com.comind;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;

/** Settings of CoMind's own features. */
public final class CoMindConfig {

    private static final String PREFS = "comind_config";

    private CoMindConfig() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Keep a copy of messages that other people delete. */
    public static boolean saveDeletedMessages() {
        return prefs().getBoolean("save_deleted", true);
    }

    public static void setSaveDeletedMessages(boolean value) {
        prefs().edit().putBoolean("save_deleted", value).apply();
    }

    /** Keep every previous version of edited messages. */
    public static boolean saveEditedMessages() {
        return prefs().getBoolean("save_edited", true);
    }

    public static void setSaveEditedMessages(boolean value) {
        prefs().edit().putBoolean("save_edited", value).apply();
    }
}
