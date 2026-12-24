package com.comind.agent;

import android.text.TextUtils;

import com.comind.history.HistoryDb;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tools the assistant can call. Reading tools run immediately; actions that change
 * something (send, mute, folders) become "pending actions" that the user confirms,
 * unless the user trusts the assistant or the chat is in auto mode.
 */
public final class AgentTools {

    private final int account;
    /** Actions waiting for the user's confirmation, as JSON objects (see {@link #execute}). */
    final ArrayList<JSONObject> pending = new ArrayList<>();
    /** True when run by a scheduled task (no user is watching). */
    final boolean background;

    /** The user's own words for this run, used to fix obviously broken arguments. */
    String userRequest;

    AgentTools(int account, boolean background) {
        this.account = account;
        this.background = background;
    }

    /** Description of the tools for the system prompt. */
    static String describe() {
        return "Инструменты (вызываются JSON-объектом {\"tool\": имя, \"args\": {...}}):\n" +
                "- list_chats {\"query\": текст или \"\", \"filter\": \"all|unread|users|groups|channels\", \"limit\": число} — найти чаты.\n" +
                "- read_chat {\"chat\": название или id, \"limit\": число} — последние сообщения чата.\n" +
                "- send_message {\"chat\": название или id, \"text\": текст} — отправить сообщение.\n" +
                "- set_notifications {\"chat\": название или id, \"duration\": \"on\" | \"off\" | срок словами, например \"2 часа\", \"30 минут\", \"1 день\"} — включить (on), выключить навсегда (off) или выключить на срок.\n" +
                "- list_folders {} — папки чатов.\n" +
                "- move_to_folder {\"chats\": [названия или id], \"folder\": название} — добавить чаты в папку (создаётся, если нет).\n" +
                "- create_task {\"instruction\": что сделать, \"time\": \"ЧЧ:ММ\" или \"\", \"every_minutes\": число или 0} — задача по таймеру (time — ежедневно в это время; every_minutes — повторять; оба пустые — один раз через минуту).\n" +
                "- list_tasks {} ; delete_task {\"id\": число}\n" +
                "- for_you {\"limit\": число} — самые интересные пользователю свежие посты каналов (лента «Для вас»).\n" +
                "- search_journal {\"query\": текст или \"\", \"chat\": название или \"\", \"type\": \"status|call|delete|edit|read|profile|\"} — журнал событий: кто был в сети, звонки, удаления, прочтения.\n" +
                "- deleted_messages {\"chat\": название или id} — сообщения, которые удалили собеседники.\n" +
                "- set_chat_ai {\"chat\": название или id, \"mode\": \"off|draft|auto\", \"persona\": текст} — разрешить ИИ отвечать в чате.\n";
    }

    /** Tools whose result is shown to the user as is. */
    static boolean isListing(String name) {
        return "list_tasks".equals(name) || "list_folders".equals(name) || "deleted_messages".equals(name)
                || "search_journal".equals(name) || "for_you".equals(name);
    }

    /** Tools that change something (done or queued for confirmation), after which the agent should report back. */
    static boolean isAction(String name) {
        switch (name) {
            case "send_message":
            case "set_notifications":
            case "move_to_folder":
            case "create_task":
            case "delete_task":
            case "set_chat_ai":
                return true;
            default:
                return false;
        }
    }

    /** Runs a tool call and returns a text result for the model. */
    String call(String name, JSONObject args) {
        try {
            switch (name) {
                case "list_chats":
                    return listChats(args.optString("query", ""), args.optString("filter", "all"), args.optInt("limit", 20));
                case "read_chat":
                    return readChat(resolveChat(args.optString("chat")), args.optInt("limit", 20));
                case "send_message":
                    return sendMessage(resolveChat(args.optString("chat")), args.optString("text"));
                case "set_notifications":
                    return setNotifications(resolveChat(args.optString("chat")),
                            durationFor(args));
                case "list_folders":
                    return listFolders();
                case "move_to_folder":
                    return moveToFolder(args.optJSONArray("chats"), args.optString("folder"));
                case "create_task":
                    return createTask(args.optString("instruction"), args.optString("time", ""), args.optInt("every_minutes", 0));
                case "list_tasks":
                    return listTasks();
                case "delete_task":
                    return AssistantStore.get().deleteTask(account, args.optLong("id")) ? "Задача удалена." : "Нет такой задачи.";
                case "for_you":
                    return forYou(args.optInt("limit", 7));
                case "search_journal":
                    return searchJournal(args.optString("query", ""), args.optString("chat", ""), args.optString("type", ""), args.optInt("limit", 20));
                case "deleted_messages":
                    return deletedMessages(resolveChat(args.optString("chat")));
                case "set_chat_ai":
                    return setChatAi(resolveChat(args.optString("chat")), args.optString("mode", "off"), args.optString("persona", ""));
                default:
                    return "Нет такого инструмента: " + name;
            }
        } catch (ToolException e) {
            return "Ошибка: " + e.getMessage();
        } catch (Exception e) {
            return "Ошибка: " + e;
        }
    }

    static final class ToolException extends Exception {
        ToolException(String message) {
            super(message);
        }
    }

    // ---- helpers ----

    private MessagesController mc() {
        return MessagesController.getInstance(account);
    }

    static <T> T onUi(Callable<T> c) throws Exception {
        AtomicReference<T> res = new AtomicReference<>();
        AtomicReference<Exception> err = new AtomicReference<>();
        CountDownLatch l = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                res.set(c.call());
            } catch (Exception e) {
                err.set(e);
            } finally {
                l.countDown();
            }
        });
        l.await();
        if (err.get() != null) {
            throw err.get();
        }
        return res.get();
    }

    String chatName(long did) {
        String n = mc().getPeerName(did);
        return TextUtils.isEmpty(n) ? String.valueOf(did) : n;
    }

    private String chatType(long did) {
        if (did > 0) {
            TLRPC.User u = mc().getUser(did);
            return u != null && u.bot ? "бот" : "личный";
        }
        TLRPC.Chat chat = mc().getChat(-did);
        if (chat == null) {
            return "чат";
        }
        return ChatObject.isChannelAndNotMegaGroup(chat) ? "канал" : "группа";
    }

    /** Finds a dialog by id or by (part of) its name. */
    long resolveChat(String ref) throws Exception {
        if (TextUtils.isEmpty(ref)) {
            throw new ToolException("не указан чат");
        }
        String r = ref.trim();
        try {
            long id = Long.parseLong(r);
            if (id != 0) {
                return id;
            }
        } catch (NumberFormatException ignore) {
        }
        String q = r.toLowerCase(Locale.ROOT).replace("@", "");
        switch (q) {
            case "избранное":
            case "избранные":
            case "сохранённые":
            case "сохраненные":
            case "saved messages":
            case "saved":
            case "себе":
            case "мне":
            case "я":
                return UserConfig.getInstance(account).getClientUserId();
        }
        ArrayList<Long> exact = new ArrayList<>();
        ArrayList<Long> partial = new ArrayList<>();
        onUi(() -> {
            for (TLRPC.Dialog d : mc().getAllDialogs()) {
                if (DialogObject.isEncryptedDialog(d.id)) {
                    continue;
                }
                String name = chatName(d.id).toLowerCase(Locale.ROOT);
                String username = "";
                if (d.id > 0) {
                    TLRPC.User u = mc().getUser(d.id);
                    if (u != null && UserObject.getPublicUsername(u) != null) {
                        username = UserObject.getPublicUsername(u).toLowerCase(Locale.ROOT);
                    }
                } else {
                    TLRPC.Chat c = mc().getChat(-d.id);
                    if (c != null && ChatObject.getPublicUsername(c) != null) {
                        username = ChatObject.getPublicUsername(c).toLowerCase(Locale.ROOT);
                    }
                }
                if (name.equals(q) || username.equals(q)) {
                    exact.add(d.id);
                } else if (name.contains(q) || (!username.isEmpty() && username.contains(q))) {
                    partial.add(d.id);
                }
            }
            return null;
        });
        if (exact.size() == 1) {
            return exact.get(0);
        }
        if (exact.isEmpty() && partial.size() == 1) {
            return partial.get(0);
        }
        ArrayList<Long> cands = exact.isEmpty() ? partial : exact;
        if (cands.isEmpty()) {
            throw new ToolException("чат «" + ref + "» не найден");
        }
        StringBuilder sb = new StringBuilder("несколько чатов подходят под «" + ref + "», уточни id: ");
        for (int i = 0; i < Math.min(8, cands.size()); i++) {
            sb.append(chatName(cands.get(i))).append(" (id ").append(cands.get(i)).append("); ");
        }
        throw new ToolException(sb.toString());
    }

    // ---- reading tools ----

    private String listChats(String query, String filter, int limit) throws Exception {
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT);
        int max = Math.max(1, Math.min(limit, 50));
        return onUi(() -> {
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (TLRPC.Dialog d : mc().getAllDialogs()) {
                if (n >= max) {
                    break;
                }
                if (DialogObject.isEncryptedDialog(d.id)) {
                    continue;
                }
                String type = chatType(d.id);
                switch (filter) {
                    case "unread":
                        if (d.unread_count == 0) continue;
                        break;
                    case "users":
                        if (!type.equals("личный")) continue;
                        break;
                    case "groups":
                        if (!type.equals("группа")) continue;
                        break;
                    case "channels":
                        if (!type.equals("канал")) continue;
                        break;
                    default:
                        break;
                }
                String name = chatName(d.id);
                if (!q.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                boolean muted = mc().isDialogMuted(d.id, 0);
                sb.append(name).append(" | id ").append(d.id).append(" | ").append(type);
                if (d.unread_count > 0) sb.append(" | непрочитано ").append(d.unread_count);
                if (muted) sb.append(" | без звука");
                int mode = AgentPrefs.chatMode(account, d.id);
                if (mode != AgentPrefs.MODE_OFF) sb.append(" | ИИ: ").append(AgentPrefs.modeName(mode));
                sb.append('\n');
                n++;
            }
            return n == 0 ? "Ничего не найдено." : sb.toString();
        });
    }

    String readChat(long did, int limit) {
        ArrayList<TLRPC.Message> msgs = MessagesStorage.getInstance(account).comindRecentMessages(did, Math.max(1, Math.min(limit, 60)));
        if (msgs.isEmpty()) {
            return "В кеше нет сообщений этого чата (откройте его, чтобы загрузить).";
        }
        SimpleDateFormat fmt = new SimpleDateFormat("dd.MM HH:mm", Locale.US);
        StringBuilder sb = new StringBuilder("Чат «" + chatName(did) + "»:\n");
        for (TLRPC.Message m : msgs) {
            if (m instanceof TLRPC.TL_messageService) {
                continue;
            }
            String who = m.out ? "Я" : (m.from_id != null ? chatName(DialogObject.getPeerDialogId(m.from_id)) : chatName(did));
            String text = com.comind.history.HistoryRecorder.describe(m);
            if (text.length() > 600) {
                text = text.substring(0, 600) + "…";
            }
            sb.append('[').append(fmt.format(new Date(m.date * 1000L))).append("] ").append(who).append(": ").append(text).append('\n');
        }
        return sb.toString();
    }

    private String listFolders() throws Exception {
        return onUi(() -> {
            StringBuilder sb = new StringBuilder();
            for (MessagesController.DialogFilter f : mc().dialogFilters) {
                if (f.isDefault()) {
                    continue;
                }
                sb.append(f.name).append(" (id ").append(f.id).append(", чатов в списке: ").append(f.alwaysShow.size()).append(")\n");
            }
            return sb.length() == 0 ? "Папок нет." : sb.toString();
        });
    }

    private String listTasks() {
        ArrayList<AssistantStore.Task> tasks = AssistantStore.get().tasks(account, true);
        if (tasks.isEmpty()) {
            return "Задач нет.";
        }
        StringBuilder sb = new StringBuilder();
        for (AssistantStore.Task t : tasks) {
            sb.append(t.describe()).append('\n');
        }
        return sb.toString();
    }

    private String forYou(int limit) {
        ArrayList<com.comind.feed.FeedActivity.Post> posts = com.comind.feed.FeedActivity.rank(account);
        if (posts.isEmpty()) {
            return "Свежих постов каналов в кэше нет.";
        }
        StringBuilder sb = new StringBuilder("Интересное в каналах:\n");
        for (int i = 0; i < Math.min(Math.max(1, Math.min(limit, 15)), posts.size()); i++) {
            com.comind.feed.FeedActivity.Post p = posts.get(i);
            String t = p.text.replace('\n', ' ');
            sb.append(i + 1).append(". ").append(p.channel).append(": ").append(t.length() > 160 ? t.substring(0, 160) + "…" : t).append('\n');
        }
        return sb.toString();
    }

    private String searchJournal(String query, String chat, String type, int limit) throws Exception {
        long did = 0;
        if (!TextUtils.isEmpty(chat)) {
            try {
                did = resolveChat(chat);
            } catch (Exception ignore) {
                // the small model sometimes fills optional fields with junk: search everywhere instead
            }
        }
        int[] types = null;
        switch (type) {
            case "status":
            case "online":
            case "в сети": types = new int[]{com.comind.journal.Journal.STATUS}; break;
            case "call": types = new int[]{com.comind.journal.Journal.CALL}; break;
            case "delete": types = new int[]{com.comind.journal.Journal.DELETE}; break;
            case "edit": types = new int[]{com.comind.journal.Journal.EDIT}; break;
            case "read": types = new int[]{com.comind.journal.Journal.READ}; break;
            case "profile": types = new int[]{com.comind.journal.Journal.PROFILE}; break;
        }
        ArrayList<com.comind.journal.JournalDb.Event> list = com.comind.journal.JournalDb.get()
                .query(account, types, did, query, 0, Math.max(1, Math.min(limit, 50)));
        if (list.isEmpty() && !TextUtils.isEmpty(query)) {
            // the model's query words often don't match the stored text literally: fall back to the latest events
            list = com.comind.journal.JournalDb.get().query(account, types, did, "", 0, Math.max(1, Math.min(limit, 50)));
            if (list.isEmpty() && types == null && query.toLowerCase(Locale.ROOT).contains("сети")) {
                list = com.comind.journal.JournalDb.get().query(account, new int[]{com.comind.journal.Journal.STATUS}, 0, "", 0, 20);
            }
        }
        if (list.isEmpty()) {
            return "В журнале ничего не найдено.";
        }
        SimpleDateFormat fmt = new SimpleDateFormat("dd.MM HH:mm", Locale.US);
        StringBuilder sb = new StringBuilder();
        for (com.comind.journal.JournalDb.Event e : list) {
            sb.append('[').append(fmt.format(new Date(e.ts))).append("] ")
                    .append(com.comind.journal.Journal.typeName(e.type)).append(" · ").append(e.title).append(": ").append(e.text).append('\n');
        }
        return sb.toString();
    }

    private String deletedMessages(long did) {
        ArrayList<HistoryDb.Entry> list = HistoryDb.get().getDeleted(account, did, 30);
        if (list.isEmpty()) {
            return "Удалённых сообщений в этом чате не сохранено.";
        }
        SimpleDateFormat fmt = new SimpleDateFormat("dd.MM HH:mm", Locale.US);
        StringBuilder sb = new StringBuilder();
        for (HistoryDb.Entry e : list) {
            sb.append('[').append(fmt.format(new Date(e.date * 1000L))).append("] ").append(chatName(e.fromId)).append(": ").append(e.text).append('\n');
        }
        return sb.toString();
    }

    // ---- actions ----

    private boolean needsConfirmation(long did, String type) {
        if (AgentPrefs.trustActions(account)) {
            return false;
        }
        return !(type.equals("send") && AgentPrefs.chatMode(account, did) == AgentPrefs.MODE_AUTO);
    }

    private String runOrQueue(JSONObject action, long did, String type, String description) throws Exception {
        action.put("desc", description);
        if (needsConfirmation(did, type)) {
            pending.add(action);
            return "Действие «" + description + "» ждёт подтверждения пользователя (кнопка под ответом). Скажи пользователю, что нужно подтвердить.";
        }
        return execute(account, action);
    }

    private String sendMessage(long did, String text) throws Exception {
        if (TextUtils.isEmpty(text)) {
            throw new ToolException("пустой текст");
        }
        JSONObject a = new JSONObject().put("type", "send").put("dialog", did).put("text", text);
        return runOrQueue(a, did, "send", "отправить в «" + chatName(did) + "»: " + text);
    }

    private static final java.util.regex.Pattern UNIT = java.util.regex.Pattern.compile(
            "(мин|час|\\dч|дн|ден|сут|нед|min|hour|day|week|навсегда|off|on|вкл|выкл)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Mute duration from the tool args; if the model's value has no unit, take the duration from the user's words. */
    int durationFor(JSONObject args) {
        String d = args.optString("duration", "");
        if (!TextUtils.isEmpty(d) && UNIT.matcher(d).find()) {
            return parseDuration(d);
        }
        if (userRequest != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "(?:на\\s+)?(\\d+(?:[.,]\\d+)?\\s*(?:минут\\S*|мин\\S*|час\\S*|ч\\b|дн\\S*|день|сут\\S*|недел\\S*))",
                    java.util.regex.Pattern.CASE_INSENSITIVE).matcher(userRequest);
            if (m.find()) {
                return parseDuration(m.group(1));
            }
            String lower = userRequest.toLowerCase(Locale.ROOT);
            if (lower.contains("на час")) return 60;
            if (lower.contains("на день") || lower.contains("на сутки")) return 1440;
            if (lower.contains("на неделю")) return 7 * 1440;
            if (lower.contains("включи")) return 0;
        }
        if (!TextUtils.isEmpty(d)) {
            return Math.min(parseDuration(d), 525_600);
        }
        return args.optInt("mute_minutes", -1);
    }

    /** "on" → 0, "off" → -1, "2 часа" / "30 минут" / "1 день" / "2 hours" → minutes. */
    static int parseDuration(String d) {
        if (d == null) {
            return -1;
        }
        String s = d.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || s.equals("off") || s.contains("навсегда") || s.equals("выкл") || s.equals("выключить")) {
            return -1;
        }
        if (s.equals("on") || s.equals("вкл") || s.equals("включить") || s.equals("0")) {
            return 0;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+(?:[.,]\\d+)?)").matcher(s);
        double n = m.find() ? Double.parseDouble(m.group(1).replace(',', '.')) : 1;
        int unit;
        if (s.contains("нед") || s.contains("week")) {
            unit = 7 * 24 * 60;
        } else if (s.contains("дн") || s.contains("ден") || s.contains("сут") || s.contains("day")) {
            unit = 24 * 60;
        } else if (s.contains("час") || s.contains("hour") || s.matches(".*\\d\\s*ч.*")) {
            unit = 60;
        } else {
            unit = 1;
        }
        return Math.max(1, (int) Math.round(n * unit));
    }

    private String setNotifications(long did, int minutes) throws Exception {
        JSONObject a = new JSONObject().put("type", "mute").put("dialog", did).put("minutes", minutes);
        String what = minutes == 0 ? "включить уведомления" : minutes < 0 ? "выключить уведомления" : "выключить уведомления на " + minutes + " мин";
        return runOrQueue(a, did, "mute", what + " в «" + chatName(did) + "»");
    }

    private String moveToFolder(JSONArray chats, String folder) throws Exception {
        if (chats == null || chats.length() == 0 || TextUtils.isEmpty(folder)) {
            throw new ToolException("нужны chats и folder");
        }
        JSONArray ids = new JSONArray();
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < chats.length(); i++) {
            long did = resolveChat(chats.optString(i));
            ids.put(did);
            if (names.length() > 0) names.append(", ");
            names.append(chatName(did));
        }
        JSONObject a = new JSONObject().put("type", "folder").put("dialogs", ids).put("folder", folder);
        return runOrQueue(a, 0, "folder", "добавить в папку «" + folder + "»: " + names);
    }

    private String setChatAi(long did, String mode, String persona) throws Exception {
        int m = "auto".equals(mode) ? AgentPrefs.MODE_AUTO : "draft".equals(mode) ? AgentPrefs.MODE_DRAFT : AgentPrefs.MODE_OFF;
        JSONObject a = new JSONObject().put("type", "chat_ai").put("dialog", did).put("mode", m).put("persona", persona);
        // Giving the AI the right to write is always confirmed by the user.
        a.put("desc", "ИИ в «" + chatName(did) + "»: " + AgentPrefs.modeName(m) + (TextUtils.isEmpty(persona) ? "" : " (" + persona + ")"));
        if (m == AgentPrefs.MODE_OFF) {
            return execute(account, a);
        }
        pending.add(a);
        return "Изменение прав ИИ ждёт подтверждения пользователя.";
    }

    private String createTask(String instruction, String time, int everyMinutes) {
        if (TextUtils.isEmpty(instruction)) {
            return "Ошибка: пустая инструкция";
        }
        AssistantStore.Task t = new AssistantStore.Task();
        t.account = account;
        t.instruction = instruction;
        t.timeOfDay = -1;
        t.everyMinutes = Math.max(0, everyMinutes);
        if (!TextUtils.isEmpty(time) && time.trim().matches("\\d{1,2}[:.]\\d{2}")) {
            String[] p = time.trim().split("[:.]");
            t.timeOfDay = Math.min(23, Integer.parseInt(p[0])) * 60 + Math.min(59, Integer.parseInt(p[1]));
            // A time of day means "daily at that time"; small models often add a bogus repeat interval too.
            t.everyMinutes = 0;
        }
        if (t.everyMinutes > 0 && t.everyMinutes < 15) {
            t.everyMinutes = 15;
        }
        t.enabled = true;
        t.nextRun = TaskScheduler.firstRun(t);
        t.id = AssistantStore.get().addTask(t);
        TaskScheduler.reschedule();
        return "Задача создана: " + t.describe() + ". Первый запуск: " +
                new SimpleDateFormat("dd.MM HH:mm", Locale.US).format(new Date(t.nextRun));
    }

    /** Executes a confirmed action. Runs on any thread. */
    static String execute(int account, JSONObject a) throws Exception {
        String result = executeInner(account, a);
        com.comind.journal.Journal.ai(account, a.optLong("dialog", 0),
                a.optString("desc", a.optString("type")) + " → " + result);
        return result;
    }

    private static String executeInner(int account, JSONObject a) throws Exception {
        String type = a.optString("type");
        MessagesController mc = MessagesController.getInstance(account);
        switch (type) {
            case "send": {
                long did = a.getLong("dialog");
                String text = a.getString("text");
                onUi(() -> {
                    SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.of(text, did));
                    return null;
                });
                return "Сообщение отправлено.";
            }
            case "draft": {
                long did = a.getLong("dialog");
                String text = a.getString("text");
                onUi(() -> {
                    MediaDataController.getInstance(account).saveDraft(did, 0, text, null, null, false, 0);
                    return null;
                });
                return "Черновик сохранён.";
            }
            case "mute": {
                long did = a.getLong("dialog");
                int minutes = a.optInt("minutes", -1);
                onUi(() -> {
                    NotificationsController nc = NotificationsController.getInstance(account);
                    if (minutes == 0) {
                        nc.muteDialog(did, 0, false);
                    } else if (minutes < 0) {
                        nc.muteDialog(did, 0, true);
                    } else {
                        nc.muteUntil(did, 0, minutes * 60);
                    }
                    return null;
                });
                return "Уведомления изменены.";
            }
            case "folder":
                return addToFolder(account, a.getJSONArray("dialogs"), a.getString("folder"));
            case "chat_ai": {
                long did = a.getLong("dialog");
                AgentPrefs.setChatMode(account, did, a.optInt("mode"));
                AgentPrefs.setChatPersona(account, did, a.optString("persona", ""));
                return "Права ИИ в чате изменены.";
            }
            default:
                return "Неизвестное действие";
        }
    }

    private static String addToFolder(int account, JSONArray dialogs, String folderName) throws Exception {
        MessagesController mc = MessagesController.getInstance(account);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>("Готово.");
        onUi(() -> {
            MessagesController.DialogFilter target = null;
            int maxId = 1;
            for (MessagesController.DialogFilter f : mc.dialogFilters) {
                maxId = Math.max(maxId, f.id);
                if (!f.isDefault() && f.name != null && f.name.equalsIgnoreCase(folderName)) {
                    target = f;
                }
            }
            TLRPC.TL_messages_updateDialogFilter req = new TLRPC.TL_messages_updateDialogFilter();
            req.flags |= 1;
            req.filter = new TLRPC.TL_dialogFilter();
            ArrayList<Long> include = new ArrayList<>();
            if (target != null) {
                req.id = target.id;
                include.addAll(target.alwaysShow);
                int fl = target.flags;
                req.filter.contacts = (fl & MessagesController.DIALOG_FILTER_FLAG_CONTACTS) != 0;
                req.filter.non_contacts = (fl & MessagesController.DIALOG_FILTER_FLAG_NON_CONTACTS) != 0;
                req.filter.groups = (fl & MessagesController.DIALOG_FILTER_FLAG_GROUPS) != 0;
                req.filter.broadcasts = (fl & MessagesController.DIALOG_FILTER_FLAG_CHANNELS) != 0;
                req.filter.bots = (fl & MessagesController.DIALOG_FILTER_FLAG_BOTS) != 0;
                req.filter.exclude_muted = (fl & MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED) != 0;
                req.filter.exclude_read = (fl & MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ) != 0;
                req.filter.exclude_archived = (fl & MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0;
                for (Long id : target.neverShow) {
                    TLRPC.InputPeer p = mc.getInputPeer(id);
                    if (p != null) req.filter.exclude_peers.add(p);
                }
            } else {
                req.id = Math.max(2, maxId + 1);
            }
            req.filter.id = req.id;
            req.filter.title = new TLRPC.TL_textWithEntities();
            req.filter.title.text = folderName;
            for (int i = 0; i < dialogs.length(); i++) {
                long did = dialogs.optLong(i);
                if (!include.contains(did)) {
                    include.add(did);
                }
            }
            for (Long did : include) {
                if (DialogObject.isEncryptedDialog(did)) {
                    continue;
                }
                TLRPC.InputPeer p = mc.getInputPeer(did);
                if (p != null && !(p instanceof TLRPC.TL_inputPeerEmpty)) {
                    req.filter.include_peers.add(p);
                }
            }
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                if (error != null) {
                    result.set("Ошибка Telegram: " + error.text);
                }
                AndroidUtilities.runOnUIThread(() -> mc.loadRemoteFilters(true));
                latch.countDown();
            });
            return null;
        });
        latch.await();
        return result.get();
    }

    /** Next run time helper used by tools; keeps Calendar import local to scheduling. */
    static long todayAt(int minutesOfDay) {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, minutesOfDay / 60);
        c.set(Calendar.MINUTE, minutesOfDay % 60);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }
}
