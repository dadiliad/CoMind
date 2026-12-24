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

    /** Event journal ("log everything"). */
    public static boolean journalEnabled() {
        return prefs().getBoolean("journal", true);
    }

    public static void setJournalEnabled(boolean value) {
        prefs().edit().putBoolean("journal", value).apply();
    }

    /** Also log contacts going online/offline (many rows). */
    public static boolean journalStatuses() {
        return prefs().getBoolean("journal_statuses", true);
    }

    public static void setJournalStatuses(boolean value) {
        prefs().edit().putBoolean("journal_statuses", value).apply();
    }

    /** How long to keep journal rows, in days; 0 = forever. */
    public static int journalKeepDays() {
        return prefs().getInt("journal_keep_days", 90);
    }

    public static void setJournalKeepDays(int value) {
        prefs().edit().putInt("journal_keep_days", value).apply();
    }

    /** Record calls automatically from the client's own audio streams. */
    public static boolean recordCalls() {
        return prefs().getBoolean("record_calls", false);
    }

    public static void setRecordCalls(boolean value) {
        prefs().edit().putBoolean("record_calls", value).apply();
    }
}
