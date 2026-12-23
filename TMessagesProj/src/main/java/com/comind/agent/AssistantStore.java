package com.comind.agent;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.util.ArrayList;

/** Messages of the "Assistant" chat and scheduled tasks, stored on the device only. */
public final class AssistantStore extends SQLiteOpenHelper {

    public static final int ROLE_USER = 0;
    public static final int ROLE_ASSISTANT = 1;
    /** A note from the app itself (action done, task result...). */
    public static final int ROLE_SYSTEM = 2;

    private static volatile AssistantStore instance;

    public static AssistantStore get() {
        if (instance == null) {
            synchronized (AssistantStore.class) {
                if (instance == null) {
                    instance = new AssistantStore(ApplicationLoader.applicationContext);
                }
            }
        }
        return instance;
    }

    private AssistantStore(Context context) {
        super(context, "comind_assistant.db", null, 1);
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, account INTEGER, role INTEGER, " +
                "text TEXT, date INTEGER, actions TEXT, voice INTEGER DEFAULT 0)");
        db.execSQL("CREATE TABLE tasks(id INTEGER PRIMARY KEY AUTOINCREMENT, account INTEGER, instruction TEXT, " +
                "time_of_day INTEGER, every_minutes INTEGER, next_run INTEGER, enabled INTEGER DEFAULT 1, created INTEGER)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    // ---- messages ----

    public static final class Message {
        public long id;
        public int role;
        public String text;
        public long date;
        /** JSON array of pending actions (see Agent.PendingAction), or null. */
        public String actions;
        public boolean voice;
    }

    public long addMessage(int account, int role, String text, String actions, boolean voice) {
        ContentValues v = new ContentValues();
        v.put("account", account);
        v.put("role", role);
        v.put("text", text);
        v.put("date", System.currentTimeMillis());
        v.put("actions", actions);
        v.put("voice", voice ? 1 : 0);
        try {
            return getWritableDatabase().insert("messages", null, v);
        } catch (Exception e) {
            FileLog.e(e);
            return -1;
        }
    }

    public void setActions(long id, String actions) {
        ContentValues v = new ContentValues();
        v.put("actions", actions);
        getWritableDatabase().update("messages", v, "id = ?", new String[]{String.valueOf(id)});
    }

    public ArrayList<Message> messages(int account, int limit) {
        ArrayList<Message> list = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, role, text, date, actions, voice FROM (SELECT * FROM messages WHERE account = ? ORDER BY id DESC LIMIT " + limit + ") ORDER BY id",
                new String[]{String.valueOf(account)})) {
            while (c.moveToNext()) {
                Message m = new Message();
                m.id = c.getLong(0);
                m.role = c.getInt(1);
                m.text = c.getString(2);
                m.date = c.getLong(3);
                m.actions = c.getString(4);
                m.voice = c.getInt(5) != 0;
                list.add(m);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return list;
    }

    public void clearMessages(int account) {
        getWritableDatabase().delete("messages", "account = ?", new String[]{String.valueOf(account)});
    }

    // ---- tasks ----

    public static final class Task {
        public long id;
        public int account;
        public String instruction;
        /** Minutes after midnight, or -1. */
        public int timeOfDay;
        /** Repeat interval in minutes, or 0 for "once" / "daily at timeOfDay". */
        public int everyMinutes;
        public long nextRun;
        public boolean enabled;

        public String describe() {
            String when;
            if (timeOfDay >= 0 && everyMinutes == 0) {
                when = String.format(java.util.Locale.US, "каждый день в %02d:%02d", timeOfDay / 60, timeOfDay % 60);
            } else if (everyMinutes > 0) {
                when = everyMinutes % 60 == 0 ? "каждые " + (everyMinutes / 60) + " ч" : "каждые " + everyMinutes + " мин";
            } else {
                when = "один раз";
            }
            return "#" + id + " (" + when + "): " + instruction;
        }
    }

    public long addTask(Task t) {
        ContentValues v = new ContentValues();
        v.put("account", t.account);
        v.put("instruction", t.instruction);
        v.put("time_of_day", t.timeOfDay);
        v.put("every_minutes", t.everyMinutes);
        v.put("next_run", t.nextRun);
        v.put("enabled", t.enabled ? 1 : 0);
        v.put("created", System.currentTimeMillis());
        return getWritableDatabase().insert("tasks", null, v);
    }

    public void updateNextRun(long id, long nextRun, boolean enabled) {
        ContentValues v = new ContentValues();
        v.put("next_run", nextRun);
        v.put("enabled", enabled ? 1 : 0);
        getWritableDatabase().update("tasks", v, "id = ?", new String[]{String.valueOf(id)});
    }

    public boolean deleteTask(int account, long id) {
        return getWritableDatabase().delete("tasks", "id = ? AND account = ?", new String[]{String.valueOf(id), String.valueOf(account)}) > 0;
    }

    /** Tasks of one account (account &lt; 0: all accounts). */
    public ArrayList<Task> tasks(int account, boolean onlyEnabled) {
        ArrayList<Task> list = new ArrayList<>();
        String where = (account >= 0 ? "account = " + account : "1") + (onlyEnabled ? " AND enabled = 1" : "");
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, account, instruction, time_of_day, every_minutes, next_run, enabled FROM tasks WHERE " + where + " ORDER BY id", null)) {
            while (c.moveToNext()) {
                Task t = new Task();
                t.id = c.getLong(0);
                t.account = c.getInt(1);
                t.instruction = c.getString(2);
                t.timeOfDay = c.getInt(3);
                t.everyMinutes = c.getInt(4);
                t.nextRun = c.getLong(5);
                t.enabled = c.getInt(6) != 0;
                list.add(t);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return list;
    }
}
