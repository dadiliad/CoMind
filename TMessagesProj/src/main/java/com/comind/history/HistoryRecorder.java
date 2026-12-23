package com.comind.history;

import com.comind.CoMindConfig;

import org.telegram.messenger.DialogObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;

/**
 * Receives messages from MessagesStorage right before Telegram removes or overwrites them
 * and keeps a copy in {@link HistoryDb}. Called on the storage queue; writing to our own
 * database is moved to a separate queue so the messenger is not slowed down.
 */
public final class HistoryRecorder {

    private static final DispatchQueue queue = new DispatchQueue("comindHistoryQueue");

    private HistoryRecorder() {
    }

    /** A cached message as read from Telegram's messages_v2 table. */
    public static final class Snapshot {
        public final long dialogId;
        public final byte[] data;
        public final TLRPC.Message message;

        public Snapshot(long dialogId, byte[] data, TLRPC.Message message) {
            this.dialogId = dialogId;
            this.data = data;
            this.message = message;
        }
    }

    public static boolean wantsDeleted() {
        return CoMindConfig.saveDeletedMessages();
    }

    public static boolean wantsEdited() {
        return CoMindConfig.saveEditedMessages();
    }

    /** Messages deleted on the server side (by the other person, an admin or by timer). */
    public static void onDeleted(int account, ArrayList<Snapshot> snapshots) {
        if (snapshots.isEmpty()) {
            return;
        }
        final long now = System.currentTimeMillis();
        queue.postRunnable(() -> {
            HistoryDb db = HistoryDb.get();
            for (Snapshot s : snapshots) {
                if (s.message == null || s.message instanceof TLRPC.TL_messageService) {
                    continue;
                }
                db.insertDeleted(account, toEntry(s, s.message.date, now));
            }
        });
    }

    /**
     * Old versions of edited messages. Telegram also sends "edit" updates for reactions,
     * views and replies, so only versions whose content actually changed are saved.
     */
    public static void onEdited(int account, ArrayList<Snapshot> oldVersions, ArrayList<TLRPC.Message> newVersions) {
        if (oldVersions.isEmpty()) {
            return;
        }
        final long now = System.currentTimeMillis();
        queue.postRunnable(() -> {
            HistoryDb db = HistoryDb.get();
            for (Snapshot s : oldVersions) {
                TLRPC.Message old = s.message;
                if (old == null) {
                    continue;
                }
                TLRPC.Message updated = findById(newVersions, old.id);
                if (updated != null && sameContent(old, updated)) {
                    continue;
                }
                int versionDate = old.edit_date != 0 ? old.edit_date : old.date;
                db.insertEdited(account, toEntry(s, versionDate, now));
            }
        });
    }

    private static HistoryDb.Entry toEntry(Snapshot s, int date, long savedAt) {
        HistoryDb.Entry e = new HistoryDb.Entry();
        e.dialogId = s.dialogId;
        e.mid = s.message.id;
        e.fromId = s.message.from_id != null ? DialogObject.getPeerDialogId(s.message.from_id) : s.dialogId;
        e.date = date;
        e.savedAt = savedAt;
        e.text = describe(s.message);
        e.data = s.data;
        return e;
    }

    private static TLRPC.Message findById(ArrayList<TLRPC.Message> list, int id) {
        if (list == null) {
            return null;
        }
        for (TLRPC.Message m : list) {
            if (m != null && m.id == id) {
                return m;
            }
        }
        return null;
    }

    private static boolean sameContent(TLRPC.Message a, TLRPC.Message b) {
        String ta = a.message == null ? "" : a.message;
        String tb = b.message == null ? "" : b.message;
        if (!ta.equals(tb)) {
            return false;
        }
        Class<?> ma = a.media == null ? null : a.media.getClass();
        Class<?> mb = b.media == null ? null : b.media.getClass();
        if (ma != mb) {
            return false;
        }
        return mediaId(a.media) == mediaId(b.media);
    }

    private static long mediaId(TLRPC.MessageMedia media) {
        if (media == null) {
            return 0;
        }
        if (media.photo != null) {
            return media.photo.id;
        }
        if (media.document != null) {
            return media.document.id;
        }
        return 0;
    }

    /** Short text for lists and search: message text or a label of its media. */
    public static String describe(TLRPC.Message m) {
        String text = m.message == null ? "" : m.message;
        String media = mediaLabel(m.media);
        if (media == null) {
            return text;
        }
        return text.isEmpty() ? media : media + " " + text;
    }

    private static String mediaLabel(TLRPC.MessageMedia media) {
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty) {
            return null;
        }
        if (media instanceof TLRPC.TL_messageMediaPhoto) {
            return "[фото]";
        }
        if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            for (TLRPC.DocumentAttribute a : media.document.attributes) {
                if (a instanceof TLRPC.TL_documentAttributeAudio) {
                    return a.voice ? "[голосовое]" : "[аудио]";
                }
                if (a instanceof TLRPC.TL_documentAttributeVideo) {
                    return a.round_message ? "[кружок]" : "[видео]";
                }
                if (a instanceof TLRPC.TL_documentAttributeSticker) {
                    return "[стикер]";
                }
            }
            return "[файл]";
        }
        if (media instanceof TLRPC.TL_messageMediaGeo || media instanceof TLRPC.TL_messageMediaGeoLive || media instanceof TLRPC.TL_messageMediaVenue) {
            return "[геопозиция]";
        }
        if (media instanceof TLRPC.TL_messageMediaContact) {
            return "[контакт]";
        }
        if (media instanceof TLRPC.TL_messageMediaPoll) {
            return "[опрос]";
        }
        if (media instanceof TLRPC.TL_messageMediaWebPage) {
            return null;
        }
        return "[медиа]";
    }

    /** Restores a saved message from its TL bytes, or null if they can't be read. */
    public static TLRPC.Message decode(byte[] data) {
        if (data == null) {
            return null;
        }
        NativeByteBuffer buffer = null;
        try {
            buffer = new NativeByteBuffer(data.length);
            buffer.writeBytes(data);
            buffer.rewind();
            return TLRPC.Message.TLdeserialize(buffer, buffer.readInt32(false), false);
        } catch (Exception e) {
            return null;
        } finally {
            if (buffer != null) {
                buffer.reuse();
            }
        }
    }
}
