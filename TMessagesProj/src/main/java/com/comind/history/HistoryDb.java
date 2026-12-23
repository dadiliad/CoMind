package com.comind.history;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.util.ArrayList;

/**
 * CoMind's own database of deleted and edited messages.
 * It is separate from Telegram's cache, so clearing the cache keeps the history.
 * Messages are stored as raw TL bytes (the same format as Telegram's messages_v2.data)
 * plus extracted text for listing and search.
 */
public final class HistoryDb extends SQLiteOpenHelper {

    private static final String NAME = "comind_history.db";
    private static final int VERSION = 1;

    private static volatile HistoryDb instance;

    public static HistoryDb get() {
        HistoryDb local = instance;
        if (local == null) {
            synchronized (HistoryDb.class) {
                local = instance;
                if (local == null) {
                    instance = local = new HistoryDb(ApplicationLoader.applicationContext);
                }
            }
        }
        return local;
    }

    private HistoryDb(Context context) {
        super(context, NAME, null, VERSION);
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE deleted_messages(" +
                "account INTEGER NOT NULL, dialog_id INTEGER NOT NULL, mid INTEGER NOT NULL, " +
                "from_id INTEGER, date INTEGER, deleted_at INTEGER, text TEXT, data BLOB, " +
                "PRIMARY KEY(account, dialog_id, mid))");
        db.execSQL("CREATE INDEX deleted_by_dialog ON deleted_messages(account, dialog_id, deleted_at)");
        db.execSQL("CREATE TABLE edited_messages(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, account INTEGER NOT NULL, dialog_id INTEGER NOT NULL, " +
                "mid INTEGER NOT NULL, from_id INTEGER, edit_date INTEGER, saved_at INTEGER, text TEXT, data BLOB)");
        db.execSQL("CREATE INDEX edited_by_message ON edited_messages(account, dialog_id, mid)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    /** One saved message: a deleted message or an earlier version of an edited one. */
    public static final class Entry {
        public long dialogId;
        public int mid;
        public long fromId;
        public int date;
        public long savedAt;
        public String text;
        public byte[] data;
    }

    void insertDeleted(int account, Entry e) {
        ContentValues v = new ContentValues();
        v.put("account", account);
        v.put("dialog_id", e.dialogId);
        v.put("mid", e.mid);
        v.put("from_id", e.fromId);
        v.put("date", e.date);
        v.put("deleted_at", e.savedAt);
        v.put("text", e.text);
        v.put("data", e.data);
        try {
            getWritableDatabase().insertWithOnConflict("deleted_messages", null, v, SQLiteDatabase.CONFLICT_IGNORE);
        } catch (Exception ex) {
            FileLog.e(ex);
        }
    }

    void insertEdited(int account, Entry e) {
        ContentValues v = new ContentValues();
        v.put("account", account);
        v.put("dialog_id", e.dialogId);
        v.put("mid", e.mid);
        v.put("from_id", e.fromId);
        v.put("edit_date", e.date);
        v.put("saved_at", e.savedAt);
        v.put("text", e.text);
        v.put("data", e.data);
        try {
            getWritableDatabase().insert("edited_messages", null, v);
        } catch (Exception ex) {
            FileLog.e(ex);
        }
    }

    /** Deleted messages of a dialog, newest first. */
    public ArrayList<Entry> getDeleted(int account, long dialogId, int limit) {
        return query("SELECT dialog_id, mid, from_id, date, deleted_at, text, data FROM deleted_messages " +
                        "WHERE account = ? AND dialog_id = ? ORDER BY deleted_at DESC, mid DESC LIMIT " + limit,
                new String[]{String.valueOf(account), String.valueOf(dialogId)});
    }

    /** Earlier versions of one message, oldest first. */
    public ArrayList<Entry> getEdits(int account, long dialogId, int mid) {
        return query("SELECT dialog_id, mid, from_id, edit_date, saved_at, text, data FROM edited_messages " +
                        "WHERE account = ? AND dialog_id = ? AND mid = ? ORDER BY id",
                new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(mid)});
    }

    public int countDeleted(int account, long dialogId) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM deleted_messages WHERE account = ? AND dialog_id = ?",
                new String[]{String.valueOf(account), String.valueOf(dialogId)})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Exception ex) {
            FileLog.e(ex);
            return 0;
        }
    }

    private ArrayList<Entry> query(String sql, String[] args) {
        ArrayList<Entry> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(sql, args)) {
            while (c.moveToNext()) {
                Entry e = new Entry();
                e.dialogId = c.getLong(0);
                e.mid = c.getInt(1);
                e.fromId = c.getLong(2);
                e.date = c.getInt(3);
                e.savedAt = c.getLong(4);
                e.text = c.getString(5);
                e.data = c.getBlob(6);
                result.add(e);
            }
        } catch (Exception ex) {
            FileLog.e(ex);
        }
        return result;
    }
}
