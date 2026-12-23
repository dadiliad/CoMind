package com.comind.agent;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;

/** What the AI may do in each chat. Nothing is allowed by default. */
public final class AgentPrefs {

    /** The AI does not write in this chat. */
    public static final int MODE_OFF = 0;
    /** The AI prepares a reply as a draft; the user sends it. */
    public static final int MODE_DRAFT = 1;
    /** The AI answers by itself. */
    public static final int MODE_AUTO = 2;

    private AgentPrefs() {
    }

    private static SharedPreferences prefs(int account) {
        return ApplicationLoader.applicationContext.getSharedPreferences("comind_agent_" + account, Context.MODE_PRIVATE);
    }

    public static int chatMode(int account, long dialogId) {
        return prefs(account).getInt("mode_" + dialogId, MODE_OFF);
    }

    public static void setChatMode(int account, long dialogId, int mode) {
        prefs(account).edit().putInt("mode_" + dialogId, mode).apply();
    }

    /** Extra instruction for replies in this chat (tone, who the user is to this person...). */
    public static String chatPersona(int account, long dialogId) {
        return prefs(account).getString("persona_" + dialogId, "");
    }

    public static void setChatPersona(int account, long dialogId, String persona) {
        prefs(account).edit().putString("persona_" + dialogId, persona).apply();
    }

    public static int maxAutoRepliesPerHour(int account) {
        return prefs(account).getInt("max_per_hour", 10);
    }

    /** Global kill switch for all automatic replies. */
    public static boolean autoRepliesEnabled(int account) {
        return prefs(account).getBoolean("auto_enabled", true);
    }

    public static void setAutoRepliesEnabled(int account, boolean value) {
        prefs(account).edit().putBoolean("auto_enabled", value).apply();
    }

    /** Execute the assistant's actions without asking for confirmation. */
    public static boolean trustActions(int account) {
        return prefs(account).getBoolean("trust", false);
    }

    public static void setTrustActions(int account, boolean value) {
        prefs(account).edit().putBoolean("trust", value).apply();
    }

    /** Mark automatic replies with a robot emoji so people know an AI answered. */
    public static boolean signAutoReplies(int account) {
        return prefs(account).getBoolean("sign", true);
    }

    public static void setSignAutoReplies(int account, boolean value) {
        prefs(account).edit().putBoolean("sign", value).apply();
    }

    public static String modeName(int mode) {
        switch (mode) {
            case MODE_DRAFT:
                return "черновик";
            case MODE_AUTO:
                return "автоответ";
            default:
                return "выключено";
        }
    }
}
