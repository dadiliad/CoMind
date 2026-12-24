package com.comind.agent;

import android.text.TextUtils;

import com.comind.ai.LlmEngine;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The assistant: a small tool-using loop on top of {@link LlmEngine}.
 * Each model turn is one JSON object, either {"tool": ..., "args": {...}} or {"reply": "..."}.
 */
public final class Agent {

    private static final int MAX_STEPS = 6;

    public interface Progress {
        void onStatus(String status);
    }

    public static final class Result {
        public String text;
        /** Actions waiting for confirmation, or null. */
        public JSONArray actions;
    }

    private Agent() {
    }

    private static String systemPrompt(int account, boolean background) {
        TLRPC.User me = UserConfig.getInstance(account).getCurrentUser();
        String name = me != null ? UserObject.getUserName(me) : "пользователь";
        String now = new SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", new Locale("ru")).format(new Date());
        return "Ты — CoMind, личный ИИ-ассистент внутри Telegram-клиента пользователя «" + name + "». " +
                "Ты помогаешь с чатами: находишь и пересказываешь переписки, отправляешь сообщения, " +
                "управляешь уведомлениями, раскладываешь чаты по папкам и создаёшь задачи по таймеру.\n\n" +
                AgentTools.describe() + "\n" +
                "ФОРМАТ: каждый твой ответ — ровно один JSON-объект без пояснений вокруг.\n" +
                "- Чтобы вызвать инструмент: {\"tool\": \"имя\", \"args\": {...}}. Затем ты получишь результат и продолжишь.\n" +
                "- Чтобы ответить пользователю: {\"reply\": \"текст ответа\"}.\n" +
                "Правила: не выдумывай содержимое чатов — сначала прочитай их инструментом. " +
                "Если не знаешь точное название чата, найди его через list_chats. " +
                "Отвечай по-русски, кратко и по делу." +
                (background ? "\nСейчас выполняется задача по расписанию: пользователь не видит процесс, в конце дай итог через reply." : "") +
                "\n\nПример:\nПользователь: что пишет Аня?\n{\"tool\": \"read_chat\", \"args\": {\"chat\": \"Аня\", \"limit\": 15}}\n" +
                "(результат инструмента)\n{\"reply\": \"Аня спрашивает, во сколько завтра встреча.\"}" +
                "\n\nСейчас " + now + ".";
    }

    /** Runs the assistant for one user request. Blocking; call from a background thread. */
    public static Result run(int account, List<AssistantStore.Message> history, String request, boolean background, Progress progress) {
        Result result = new Result();
        String unavailable = LlmEngine.unavailableReason();
        if (unavailable != null) {
            result.text = unavailable;
            return result;
        }
        AgentTools tools = new AgentTools(account, background);
        tools.userRequest = request;
        List<LlmEngine.Msg> msgs = new ArrayList<>();
        msgs.add(new LlmEngine.Msg("system", systemPrompt(account, background)));
        if (history != null) {
            int from = Math.max(0, history.size() - 10);
            for (int i = from; i < history.size(); i++) {
                AssistantStore.Message m = history.get(i);
                if (m.role == AssistantStore.ROLE_USER) {
                    msgs.add(new LlmEngine.Msg("user", m.text));
                } else if (m.role == AssistantStore.ROLE_ASSISTANT) {
                    msgs.add(new LlmEngine.Msg("assistant", jsonReply(m.text)));
                }
            }
        }
        msgs.add(new LlmEngine.Msg("user", request));

        try {
            java.util.HashSet<String> seenCalls = new java.util.HashSet<>();
            boolean forceReply = false;
            String lastToolResult = null;
            for (int step = 0; step < MAX_STEPS; step++) {
                if (progress != null) {
                    progress.onStatus(step == 0 ? "думаю…" : "продолжаю…");
                }
                boolean replyOnly = forceReply || step == MAX_STEPS - 1;
                String out = LlmEngine.chat(msgs, replyOnly ? LlmEngine.REPLY_GRAMMAR : LlmEngine.JSON_GRAMMAR,
                        replyOnly ? 300 : 512, 0f, null);
                JSONObject obj = parseJson(out);
                if (obj == null) {
                    result.text = out;
                    break;
                }
                if (obj.has("tool") && !replyOnly) {
                    String tool = obj.optString("tool");
                    JSONObject args = obj.optJSONObject("args");
                    if (args == null) {
                        args = new JSONObject();
                    }
                    String signature = tool + " " + args;
                    android.util.Log.i("CoMindAgent", "tool call: " + signature);
                    msgs.add(new LlmEngine.Msg("assistant", out));
                    if (!seenCalls.add(signature)) {
                        // The small model tends to loop on the same call: make it answer now.
                        forceReply = true;
                        msgs.add(new LlmEngine.Msg("user", "Этот инструмент уже вызывался с теми же аргументами. " +
                                "Ответь пользователю по уже полученным результатам: {\"reply\": ...}."));
                        continue;
                    }
                    if (progress != null) {
                        progress.onStatus("инструмент: " + tool);
                    }
                    String toolResult = tools.call(tool, args);
                    if (toolResult.length() > 6000) {
                        toolResult = toolResult.substring(0, 6000) + "\n…(обрезано)";
                    }
                    lastToolResult = toolResult;
                    if (AgentTools.isListing(tool)) {
                        // Already a readable answer; a small model would only paraphrase it badly.
                        result.text = toolResult;
                        break;
                    }
                    if (AgentTools.isAction(tool)) {
                        // An action was done or queued for confirmation: report it instead of wandering on.
                        forceReply = true;
                        msgs.add(new LlmEngine.Msg("user", "Результат инструмента " + tool + ":\n" + toolResult +
                                "\n\nДействие обработано. Кратко сообщи пользователю результат: {\"reply\": ...}."));
                    } else {
                        msgs.add(new LlmEngine.Msg("user", "Результат инструмента " + tool + ":\n" + toolResult +
                                "\n\nЕсли этого достаточно — ответь через {\"reply\": ...}, иначе вызови другой инструмент."));
                    }
                    continue;
                }
                String reply = obj.optString("reply", null);
                if (reply == null) {
                    reply = obj.optString("text", obj.optString("answer", null));
                }
                if (TextUtils.isEmpty(reply)) {
                    reply = lastToolResult != null ? lastToolResult : out;
                }
                result.text = reply;
                break;
            }
            if (TextUtils.isEmpty(result.text)) {
                result.text = lastToolResult != null ? lastToolResult
                        : "Не успел закончить за " + MAX_STEPS + " шагов. Попробуйте сформулировать проще.";
            }
        } catch (Exception e) {
            FileLog.e(e);
            result.text = "Ошибка модели: " + e.getMessage();
        }
        if (!tools.pending.isEmpty()) {
            result.actions = new JSONArray(tools.pending);
        }
        return result;
    }

    private static String jsonReply(String text) {
        try {
            return new JSONObject().put("reply", text == null ? "" : text).toString();
        } catch (Exception e) {
            return "{\"reply\": \"\"}";
        }
    }

    static JSONObject parseJson(String s) {
        if (TextUtils.isEmpty(s)) {
            return null;
        }
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) {
            return null;
        }
        try {
            return new JSONObject(s.substring(a, b + 1));
        } catch (Exception e) {
            return null;
        }
    }

    // ---- replies on the user's behalf ----

    /**
     * Writes a reply for a chat where the user allowed the AI. Plain text, not JSON.
     * @param transcript the recent messages as produced by {@link AgentTools#readChat}
     */
    public static String draftReply(int account, String chatName, String transcript, String persona) throws Exception {
        String unavailable = LlmEngine.unavailableReason();
        if (unavailable != null) {
            throw new Exception(unavailable);
        }
        TLRPC.User me = UserConfig.getInstance(account).getCurrentUser();
        String myName = me != null ? UserObject.getUserName(me) : "пользователь";
        List<LlmEngine.Msg> msgs = new ArrayList<>();
        msgs.add(new LlmEngine.Msg("system",
                "Ты пишешь ответ от имени «" + myName + "» (в переписке это «Я») в Telegram-чате «" + chatName + "». " +
                        "Ответь на последние сообщения собеседника: коротко, естественно, на его языке, без кавычек и пояснений. " +
                        "Не придумывай факты и обещания, которых нет в переписке; если нужен ответ, который знает только сам пользователь, вежливо скажи, что ответишь позже." +
                        (TextUtils.isEmpty(persona) ? "" : "\nУказания пользователя для этого чата: " + persona)));
        msgs.add(new LlmEngine.Msg("user", transcript + "\n\nНапиши только текст ответа."));
        String out = LlmEngine.chat(msgs, false, 200, 0.6f, null);
        return out == null ? "" : out.replaceAll("^\"|\"$", "").trim();
    }
}
