package com.comind.journal;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.text.TextUtils;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.util.ArrayList;
import java.util.List;

/** Event journal storage: one row per event, separate from Telegram's cache. */
public final class JournalDb extends SQLiteOpenHelper {

    private static final String NAME = "comind_journal.db";
    private static final int VERSION = 1;

    private static volatile JournalDb instance;

    public static JournalDb get() {
        JournalDb local = instance;
        if (local == null) {
            synchronized (JournalDb.class) {
                local = instance;
                if (local == null) {
                    instance = local = new JournalDb(ApplicationLoader.applicationContext);
                }
            }
        }
        return local;
    }

    /** One journal row. */
    public static final class Event {
        public long id;
        public int account;
        public long ts;
        public int type;
        public long dialogId;
        public long userId;
        public int msgId;
        public String title;
        public String text;
    }

    private JournalDb(Context context) {
        super(context, NAME, null, VERSION);
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, account INTEGER NOT NULL, ts INTEGER NOT NULL, " +
                "type INTEGER NOT NULL, dialog_id INTEGER, user_id INTEGER, msg_id INTEGER, title TEXT, text TEXT)");
        db.execSQL("CREATE INDEX events_by_time ON events(account, ts)");
        db.execSQL("CREATE INDEX events_by_dialog ON events(account, dialog_id, ts)");
        db.execSQL("CREATE INDEX events_by_type ON events(account, type, ts)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    void insert(List<Event> events) {
        if (events.isEmpty()) {
            return;
        }
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                ContentValues v = new ContentValues();
                for (Event e : events) {
                    v.clear();
                    v.put("account", e.account);
                    v.put("ts", e.ts);
                    v.put("type", e.type);
                    v.put("dialog_id", e.dialogId);
                    v.put("user_id", e.userId);
                    v.put("msg_id", e.msgId);
                    v.put("title", e.title);
                    v.put("text", e.text);
                    db.insert("events", null, v);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /**
     * Newest events first.
     * @param types allowed types, or null for all
     * @param dialogId 0 for all chats
     * @param query text to find in the title or text, or empty
     * @param beforeTs only events older than this (for paging), or 0
     */
    public ArrayList<Event> query(int account, int[] types, long dialogId, String query, long beforeTs, int limit) {
        ArrayList<Event> out = new ArrayList<>();
        StringBuilder where = new StringBuilder("account = ?");
        ArrayList<String> args = new ArrayList<>();
        args.add(String.valueOf(account));
        if (types != null && types.length > 0) {
            where.append(" AND type IN (");
            for (int i = 0; i < types.length; i++) {
                where.append(i == 0 ? "?" : ",?");
                args.add(String.valueOf(types[i]));
            }
            where.append(")");
        }
        if (dialogId != 0) {
            where.append(" AND (dialog_id = ? OR user_id = ?)");
            args.add(String.valueOf(dialogId));
            args.add(String.valueOf(dialogId));
        }
        if (!TextUtils.isEmpty(query)) {
            where.append(" AND (title LIKE ? OR text LIKE ?)");
            String like = "%" + query.replace("%", "") + "%";
            args.add(like);
            args.add(like);
        }
        if (beforeTs > 0) {
            where.append(" AND ts < ?");
            args.add(String.valueOf(beforeTs));
        }
        try (Cursor c = getReadableDatabase().query("events",
                new String[]{"id", "account", "ts", "type", "dialog_id", "user_id", "msg_id", "title", "text"},
                where.toString(), args.toArray(new String[0]), null, null, "ts DESC, id DESC", String.valueOf(limit))) {
            while (c.moveToNext()) {
                Event e = new Event();
                e.id = c.getLong(0);
                e.account = c.getInt(1);
                e.ts = c.getLong(2);
                e.type = c.getInt(3);
                e.dialogId = c.getLong(4);
                e.userId = c.getLong(5);
                e.msgId = c.getInt(6);
                e.title = c.getString(7);
                e.text = c.getString(8);
                out.add(e);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return out;
    }

    public int count(int account) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM events WHERE account = ?",
                new String[]{String.valueOf(account)})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Exception e) {
            FileLog.e(e);
            return 0;
        }
    }

    void deleteOlderThan(long ts) {
        try {
            getWritableDatabase().delete("events", "ts < ?", new String[]{String.valueOf(ts)});
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public void clear(int account) {
        try {
            getWritableDatabase().delete("events", "account = ?", new String[]{String.valueOf(account)});
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
