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

    /** Stories strip above the chat list. */
    public static boolean storiesInChatList() {
        return prefs().getBoolean("stories_chat_list", true);
    }

    public static void setStoriesInChatList(boolean value) {
        prefs().edit().putBoolean("stories_chat_list", value).apply();
    }

    /** Story rings around avatars in the chat list, chats and member lists. */
    public static boolean storiesAvatarRings() {
        return prefs().getBoolean("stories_rings", true);
    }

    public static void setStoriesAvatarRings(boolean value) {
        prefs().edit().putBoolean("stories_rings", value).apply();
    }

    /** Stories on the profile screen (ring on the big avatar and the stories row). */
    public static boolean storiesInProfile() {
        return prefs().getBoolean("stories_profile", true);
    }

    public static void setStoriesInProfile(boolean value) {
        prefs().edit().putBoolean("stories_profile", value).apply();
    }
}
