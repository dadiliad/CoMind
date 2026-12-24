package com.comind.journal;

import android.text.TextUtils;

import com.comind.CoMindConfig;
import com.comind.history.HistoryRecorder;

import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_phone;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.List;

/**
 * Records "everything": messages, edits, deletions, reads, online statuses, profile changes,
 * calls, reactions, membership changes and the AI assistant's own actions.
 * Fields are extracted on the caller's thread (cheap), rows are written in batches on a background queue.
 */
public final class Journal {

    public static final int MSG_IN = 1;
    public static final int MSG_OUT = 2;
    public static final int EDIT = 3;
    public static final int DELETE = 4;
    public static final int READ = 5;
    public static final int STATUS = 6;
    public static final int PROFILE = 7;
    public static final int CALL = 8;
    public static final int REACTION = 9;
    public static final int MEMBER = 10;
    public static final int AI = 11;

    public static final int[] ALL_TYPES = {MSG_IN, MSG_OUT, EDIT, DELETE, READ, STATUS, PROFILE, CALL, REACTION, MEMBER, AI};

    public static String typeName(int type) {
        switch (type) {
            case MSG_IN: return "Входящее";
            case MSG_OUT: return "Исходящее";
            case EDIT: return "Изменено";
            case DELETE: return "Удалено";
            case READ: return "Прочитано";
            case STATUS: return "В сети";
            case PROFILE: return "Профиль";
            case CALL: return "Звонок";
            case REACTION: return "Реакция";
            case MEMBER: return "Участники";
            case AI: return "ИИ";
            default: return "Событие";
        }
    }

    private static final DispatchQueue queue = new DispatchQueue("comindJournal");
    private static final ArrayList<JournalDb.Event> pending = new ArrayList<>();
    private static boolean flushScheduled;
    private static boolean initialized;
    private static final boolean[] registered = new boolean[UserConfig.MAX_ACCOUNT_COUNT];

    private Journal() {
    }

    /** Registers the observers for messages sent from this device and trims old rows. Call on the UI thread. */
    public static void init() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (registered[a] || !UserConfig.getInstance(a).isClientActivated()) {
                continue;
            }
            registered[a] = true;
            final int account = a;
            NotificationCenter.getInstance(a).addObserver((id, acc, args) -> {
                if (id == NotificationCenter.messageReceivedByServer && args.length > 2 && args[2] instanceof TLRPC.Message) {
                    onSent(account, (TLRPC.Message) args[2]);
                }
            }, NotificationCenter.messageReceivedByServer);
        }
        if (initialized) {
            return;
        }
        initialized = true;
        long keepDays = CoMindConfig.journalKeepDays();
        if (keepDays > 0) {
            queue.postRunnable(() -> JournalDb.get().deleteOlderThan(System.currentTimeMillis() - keepDays * 86_400_000L), 5000);
        }
    }

    /** Hook from MessagesController.processUpdateArray, before the updates are applied. */
    public static void onUpdates(int account, List<TLRPC.Update> updates, List<TLRPC.User> users, List<TLRPC.Chat> chats) {
        if (!CoMindConfig.journalEnabled() || updates == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long self = UserConfig.getInstance(account).getClientUserId();
        boolean statuses = CoMindConfig.journalStatuses();
        ArrayList<JournalDb.Event> out = new ArrayList<>();
        for (int i = 0, n = updates.size(); i < n; i++) {
            TLRPC.Update u = updates.get(i);
            try {
                if (u instanceof TL_update.TL_updateNewMessage || u instanceof TL_update.TL_updateNewChannelMessage) {
                    TLRPC.Message m = u instanceof TL_update.TL_updateNewMessage
                            ? ((TL_update.TL_updateNewMessage) u).message : ((TL_update.TL_updateNewChannelMessage) u).message;
                    if (m == null || m instanceof TLRPC.TL_messageEmpty) {
                        continue;
                    }
                    long did = dialogOf(m);
                    long from = m.from_id != null ? peerId(m.from_id) : did;
                    out.add(event(account, now, m.out ? MSG_OUT : MSG_IN, did, from, m.id,
                            chatTitle(account, did, users, chats) + (from != did && from != 0 && !m.out ? " · " + peerName(account, from, users, chats) : ""),
                            HistoryRecorder.describe(m)));
                } else if (u instanceof TL_update.TL_updateEditMessage || u instanceof TL_update.TL_updateEditChannelMessage) {
                    TLRPC.Message m = u instanceof TL_update.TL_updateEditMessage
                            ? ((TL_update.TL_updateEditMessage) u).message : ((TL_update.TL_updateEditChannelMessage) u).message;
                    if (m == null || m.edit_hide) {
                        continue;
                    }
                    long did = dialogOf(m);
                    long from = m.from_id != null ? peerId(m.from_id) : did;
                    out.add(event(account, now, EDIT, did, from, m.id, chatTitle(account, did, users, chats),
                            "Новая версия: " + HistoryRecorder.describe(m)));
                } else if (u instanceof TL_update.TL_updateDeleteMessages) {
                    ArrayList<Integer> ids = ((TL_update.TL_updateDeleteMessages) u).messages;
                    out.add(event(account, now, DELETE, 0, 0, ids.isEmpty() ? 0 : ids.get(0), "Личные чаты и группы",
                            "Удалено сообщений: " + ids.size() + " " + ids));
                } else if (u instanceof TL_update.TL_updateDeleteChannelMessages) {
                    TL_update.TL_updateDeleteChannelMessages d = (TL_update.TL_updateDeleteChannelMessages) u;
                    long did = -d.channel_id;
                    out.add(event(account, now, DELETE, did, 0, d.messages.isEmpty() ? 0 : d.messages.get(0),
                            chatTitle(account, did, users, chats), "Удалено сообщений: " + d.messages.size() + " " + d.messages));
                } else if (u instanceof TL_update.TL_updateReadHistoryOutbox) {
                    TL_update.TL_updateReadHistoryOutbox r = (TL_update.TL_updateReadHistoryOutbox) u;
                    long did = peerId(r.peer);
                    out.add(event(account, now, READ, did, did, r.max_id, chatTitle(account, did, users, chats),
                            "Собеседник прочитал ваши сообщения до #" + r.max_id));
                } else if (u instanceof TL_update.TL_updateUserStatus) {
                    if (!statuses) {
                        continue;
                    }
                    TL_update.TL_updateUserStatus s = (TL_update.TL_updateUserStatus) u;
                    if (s.user_id == self) {
                        continue;
                    }
                    String text;
                    if (s.status instanceof TLRPC.TL_userStatusOnline) {
                        text = "в сети";
                    } else if (s.status instanceof TLRPC.TL_userStatusOffline) {
                        text = "вышел из сети";
                    } else {
                        text = "статус скрыт";
                    }
                    out.add(event(account, now, STATUS, s.user_id, s.user_id, 0, peerName(account, s.user_id, users, chats), text));
                } else if (u instanceof TL_update.TL_updateUserName) {
                    TL_update.TL_updateUserName un = (TL_update.TL_updateUserName) u;
                    String newName = (un.first_name + " " + (un.last_name == null ? "" : un.last_name)).trim();
                    out.add(event(account, now, PROFILE, un.user_id, un.user_id, 0, peerName(account, un.user_id, null, null),
                            "Новое имя: " + newName));
                } else if (u instanceof TL_update.TL_updateUserPhone) {
                    TL_update.TL_updateUserPhone up = (TL_update.TL_updateUserPhone) u;
                    out.add(event(account, now, PROFILE, up.user_id, up.user_id, 0, peerName(account, up.user_id, users, chats),
                            "Новый номер телефона: " + up.phone));
                } else if (u instanceof TL_update.TL_updateUser) {
                    long uid = ((TL_update.TL_updateUser) u).user_id;
                    out.add(event(account, now, PROFILE, uid, uid, 0, peerName(account, uid, users, chats),
                            "Профиль изменён (фото, имя пользователя или другое)"));
                } else if (u instanceof TL_update.TL_updatePhoneCall) {
                    TL_phone.PhoneCall call = ((TL_update.TL_updatePhoneCall) u).phone_call;
                    if (call == null) {
                        continue;
                    }
                    long other = call.admin_id == self ? call.participant_id : call.admin_id;
                    String state = call.getClass().getSimpleName().replace("TL_phoneCall", "");
                    String text;
                    switch (state) {
                        case "Requested": text = (call.video ? "Входящий видеозвонок" : "Входящий звонок"); break;
                        case "Waiting": text = "Исходящий звонок, ожидание ответа"; break;
                        case "Accepted": text = "Звонок принят"; break;
                        case "": text = "Разговор начался"; break;
                        case "Discarded": text = "Звонок завершён" + (call.duration > 0 ? ", длительность " + call.duration + " с" : " (без ответа)"); break;
                        default: text = "Звонок: " + state; break;
                    }
                    out.add(event(account, now, CALL, other, other, 0, peerName(account, other, users, chats), text));
                } else if (u instanceof TL_update.TL_updateMessageReactions) {
                    TL_update.TL_updateMessageReactions r = (TL_update.TL_updateMessageReactions) u;
                    long did = peerId(r.peer);
                    StringBuilder sb = new StringBuilder();
                    if (r.reactions != null && r.reactions.results != null) {
                        for (TLRPC.ReactionCount rc : r.reactions.results) {
                            String emo = rc.reaction instanceof TLRPC.TL_reactionEmoji ? ((TLRPC.TL_reactionEmoji) rc.reaction).emoticon : "★";
                            sb.append(emo).append('×').append(rc.count).append(' ');
                        }
                        if (r.reactions.recent_reactions != null && !r.reactions.recent_reactions.isEmpty()) {
                            TLRPC.MessagePeerReaction last = r.reactions.recent_reactions.get(0);
                            if (last.peer_id != null) {
                                sb.append("— последняя от ").append(peerName(account, peerId(last.peer_id), users, chats));
                            }
                        }
                    }
                    out.add(event(account, now, REACTION, did, 0, r.msg_id, chatTitle(account, did, users, chats),
                            "Реакции на сообщение #" + r.msg_id + ": " + (sb.length() == 0 ? "сняты" : sb.toString().trim())));
                } else if (u instanceof TL_update.TL_updateChannelParticipant) {
                    TL_update.TL_updateChannelParticipant p = (TL_update.TL_updateChannelParticipant) u;
                    long did = -p.channel_id;
                    String text = p.new_participant == null ? "покинул(а) чат или удалён(а)"
                            : p.prev_participant == null ? "вступил(а) в чат" : "права участника изменены";
                    out.add(event(account, now, MEMBER, did, p.user_id, 0, chatTitle(account, did, users, chats),
                            peerName(account, p.user_id, users, chats) + " " + text));
                }
            } catch (Throwable t) {
                // never let the journal break update processing
            }
        }
        enqueue(out);
    }

    /** A message this device sent got its server id. */
    private static void onSent(int account, TLRPC.Message m) {
        if (!CoMindConfig.journalEnabled() || m == null) {
            return;
        }
        long did = m.dialog_id != 0 ? m.dialog_id : dialogOf(m);
        ArrayList<JournalDb.Event> list = new ArrayList<>(1);
        list.add(event(account, System.currentTimeMillis(), MSG_OUT, did, UserConfig.getInstance(account).getClientUserId(), m.id,
                chatTitle(account, did, null, null), HistoryRecorder.describe(m)));
        enqueue(list);
    }

    /** Records something the AI assistant did. */
    public static void ai(int account, long dialogId, String text) {
        if (!CoMindConfig.journalEnabled()) {
            return;
        }
        ArrayList<JournalDb.Event> list = new ArrayList<>(1);
        list.add(event(account, System.currentTimeMillis(), AI, dialogId, 0, 0,
                dialogId != 0 ? chatTitle(account, dialogId, null, null) : "Ассистент", text));
        enqueue(list);
    }

    // ---- helpers ----

    private static void enqueue(ArrayList<JournalDb.Event> events) {
        if (events.isEmpty()) {
            return;
        }
        synchronized (pending) {
            pending.addAll(events);
            if (flushScheduled) {
                return;
            }
            flushScheduled = true;
        }
        queue.postRunnable(Journal::flush, 1500);
    }

    private static void flush() {
        ArrayList<JournalDb.Event> batch;
        synchronized (pending) {
            batch = new ArrayList<>(pending);
            pending.clear();
            flushScheduled = false;
        }
        JournalDb.get().insert(batch);
    }

    private static JournalDb.Event event(int account, long ts, int type, long dialogId, long userId, int msgId, String title, String text) {
        JournalDb.Event e = new JournalDb.Event();
        e.account = account;
        e.ts = ts;
        e.type = type;
        e.dialogId = dialogId;
        e.userId = userId;
        e.msgId = msgId;
        e.title = title;
        e.text = text;
        return e;
    }

    private static long peerId(TLRPC.Peer p) {
        if (p == null) {
            return 0;
        }
        if (p.user_id != 0) {
            return p.user_id;
        }
        if (p.chat_id != 0) {
            return -p.chat_id;
        }
        return -p.channel_id;
    }

    /** Dialog id of a message without modifying it. */
    private static long dialogOf(TLRPC.Message m) {
        if (m.dialog_id != 0) {
            return m.dialog_id;
        }
        if (m.peer_id == null) {
            return 0;
        }
        if (m.peer_id.chat_id != 0) {
            return -m.peer_id.chat_id;
        }
        if (m.peer_id.channel_id != 0) {
            return -m.peer_id.channel_id;
        }
        if (m.from_id == null || m.out) {
            return m.peer_id.user_id;
        }
        return m.from_id.user_id;
    }

    private static String chatTitle(int account, long did, List<TLRPC.User> users, List<TLRPC.Chat> chats) {
        return peerName(account, did, users, chats);
    }

    private static String peerName(int account, long id, List<TLRPC.User> users, List<TLRPC.Chat> chats) {
        if (id == 0) {
            return "";
        }
        if (id > 0) {
            if (users != null) {
                for (int i = 0; i < users.size(); i++) {
                    TLRPC.User u = users.get(i);
                    if (u != null && u.id == id) {
                        return UserObject.getUserName(u);
                    }
                }
            }
            TLRPC.User u = MessagesController.getInstance(account).getUser(id);
            return u != null ? UserObject.getUserName(u) : String.valueOf(id);
        }
        if (chats != null) {
            for (int i = 0; i < chats.size(); i++) {
                TLRPC.Chat c = chats.get(i);
                if (c != null && c.id == -id) {
                    return c.title;
                }
            }
        }
        TLRPC.Chat c = MessagesController.getInstance(account).getChat(-id);
        return c != null && !TextUtils.isEmpty(c.title) ? c.title : String.valueOf(id);
    }
}
