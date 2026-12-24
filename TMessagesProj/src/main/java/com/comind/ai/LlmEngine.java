package com.comind.ai;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The language model used by CoMind: an on-device GGUF model run by llama.cpp, or an
 * OpenAI-compatible server (Ollama, LM Studio, llama-server...) for weak phones.
 * All generation runs one at a time on its own thread.
 */
public final class LlmEngine {

    public static final int BACKEND_LOCAL = 0;
    public static final int BACKEND_REMOTE = 1;

    /** A downloadable on-device model. */
    public static final class ModelInfo {
        public final String id;
        public final String title;
        public final String url;
        public final long approxBytes;

        ModelInfo(String id, String title, String url, long approxBytes) {
            this.id = id;
            this.title = title;
            this.url = url;
            this.approxBytes = approxBytes;
        }

        public File file() {
            return new File(modelsDir(), id + ".gguf");
        }

        public boolean isDownloaded() {
            File f = file();
            return f.exists() && f.length() > approxBytes / 2;
        }
    }

    public static final ModelInfo[] MODELS = {
            new ModelInfo("qwen2.5-0.5b-q4", "Qwen2.5 0.5B — быстрая, простая (~400 МБ)",
                    "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf", 400_000_000L),
            new ModelInfo("qwen2.5-1.5b-q4", "Qwen2.5 1.5B — рекомендуется (~1.1 ГБ)",
                    "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf", 1_000_000_000L),
            new ModelInfo("qwen2.5-3b-q4", "Qwen2.5 3B — умнее, медленнее, нужно 6+ ГБ ОЗУ (~2 ГБ)",
                    "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf", 1_900_000_000L),
    };

    /** One chat message for the model. */
    public static final class Msg {
        public final String role;
        public final String content;

        public Msg(String role, String content) {
            this.role = role;
            this.content = content;
        }
    }

    public interface StreamListener {
        void onPartial(String textSoFar);
    }

    public interface ProgressListener {
        void onProgress(long done, long total);

        void onDone(String error);
    }

    /** GBNF for a single JSON object (from llama.cpp grammars/json.gbnf). */
    public static final String JSON_GRAMMAR =
            "root   ::= object\n" +
            "value  ::= object | array | string | number | (\"true\" | \"false\" | \"null\") ws\n" +
            "object ::= \"{\" ws ( string \":\" ws value (\",\" ws string \":\" ws value)* )? \"}\" ws\n" +
            "array  ::= \"[\" ws ( value (\",\" ws value)* )? \"]\" ws\n" +
            "string ::= \"\\\"\" ( [^\"\\\\\\x7F\\x00-\\x1F] | \"\\\\\" ([\"\\\\bfnrt] | \"u\" [0-9a-fA-F]{4}) )* \"\\\"\" ws\n" +
            "number ::= (\"-\"? ([0-9] | [1-9] [0-9]{0,15})) (\".\" [0-9]+)? ([eE] [-+]? [0-9] [1-9]{0,15})? ws\n" +
            "ws     ::= | \" \" | \"\\n\" [ \\t]{0,20}\n";

    /** GBNF that only allows the final answer: {"reply": "..."}. */
    public static final String REPLY_GRAMMAR =
            "root   ::= \"{\" ws \"\\\"reply\\\"\" ws \":\" ws string \"}\" ws\n" +
            "string ::= \"\\\"\" ( [^\"\\\\\\x7F\\x00-\\x1F] | \"\\\\\" ([\"\\\\bfnrt] | \"u\" [0-9a-fA-F]{4}) )* \"\\\"\" ws\n" +
            "ws     ::= | \" \" | \"\\n\" [ \\t]{0,20}\n";

    private static final DispatchQueue queue = new DispatchQueue("comindLlm");
    private static long handle;
    private static String loadedPath;
    private static volatile boolean downloading;

    private LlmEngine() {
    }

    // ---- settings ----

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("comind_llm", Context.MODE_PRIVATE);
    }

    public static int backend() {
        return prefs().getInt("backend", BACKEND_LOCAL);
    }

    public static void setBackend(int b) {
        prefs().edit().putInt("backend", b).apply();
    }

    public static String selectedModelId() {
        return prefs().getString("model", MODELS[1].id);
    }

    public static void setSelectedModelId(String id) {
        prefs().edit().putString("model", id).apply();
    }

    public static String remoteUrl() {
        return prefs().getString("remote_url", "http://192.168.1.10:11434/v1");
    }

    public static String remoteModel() {
        return prefs().getString("remote_model", "qwen2.5:7b");
    }

    public static String remoteKey() {
        return prefs().getString("remote_key", "");
    }

    public static void setRemote(String url, String model, String key) {
        prefs().edit().putString("remote_url", url).putString("remote_model", model).putString("remote_key", key).apply();
    }

    public static ModelInfo selectedModel() {
        String id = selectedModelId();
        for (ModelInfo m : MODELS) {
            if (m.id.equals(id)) {
                return m;
            }
        }
        return MODELS[1];
    }

    public static File modelsDir() {
        File dir = new File(ApplicationLoader.applicationContext.getFilesDir(), "comind_models");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    /** Human-readable reason why the model can't answer now, or null if it can. */
    public static String unavailableReason() {
        if (backend() == BACKEND_REMOTE) {
            return TextUtils.isEmpty(remoteUrl()) ? "Не указан адрес сервера модели." : null;
        }
        if (!selectedModel().isDownloaded()) {
            return downloading ? "Модель ещё скачивается." : "Модель не скачана. Откройте Настройки → CoMind → «Модель ИИ».";
        }
        return null;
    }

    // ---- generation ----

    /**
     * Blocking chat completion; call from a background thread.
     * @param json constrain the answer to one JSON object
     */
    public static String chat(List<Msg> messages, boolean json, int maxTokens, float temperature, StreamListener listener) throws Exception {
        return chat(messages, json ? JSON_GRAMMAR : null, maxTokens, temperature, listener);
    }

    /**
     * Blocking chat completion constrained by a GBNF grammar (null = free text); call from a background thread.
     * Remote servers get JSON mode instead of the grammar.
     */
    public static String chat(List<Msg> messages, String grammar, int maxTokens, float temperature, StreamListener listener) throws Exception {
        if (backend() == BACKEND_REMOTE) {
            return chatRemote(messages, grammar != null, maxTokens, temperature);
        }
        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<Exception> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        queue.postRunnable(() -> {
            try {
                result.set(chatLocal(messages, grammar, maxTokens, temperature, listener));
            } catch (Exception e) {
                error.set(e);
            } finally {
                latch.countDown();
            }
        });
        latch.await();
        if (error.get() != null) {
            throw error.get();
        }
        return result.get();
    }

    private static String chatLocal(List<Msg> messages, String grammarText, int maxTokens, float temperature, StreamListener listener) throws Exception {
        if (!LlamaBridge.ensureLoaded()) {
            throw new Exception("Не удалось загрузить libcomindllm: " + LlamaBridge.loadErrorText());
        }
        ModelInfo model = selectedModel();
        if (!model.isDownloaded()) {
            throw new Exception("Модель не скачана");
        }
        String path = model.file().getAbsolutePath();
        if (handle == 0 || !path.equals(loadedPath)) {
            if (handle != 0) {
                LlamaBridge.nativeFree(handle);
                handle = 0;
            }
            int threads = Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors() - 2));
            handle = LlamaBridge.nativeLoad(path, 4096, threads);
            if (handle == 0) {
                throw new Exception("Не удалось загрузить модель (мало памяти или файл повреждён)");
            }
            loadedPath = path;
        }
        byte[][] roles = new byte[messages.size()][];
        byte[][] contents = new byte[messages.size()][];
        for (int i = 0; i < messages.size(); i++) {
            roles[i] = messages.get(i).role.getBytes(StandardCharsets.UTF_8);
            contents[i] = messages.get(i).content.getBytes(StandardCharsets.UTF_8);
        }
        ByteArrayOutputStream acc = new ByteArrayOutputStream();
        LlamaBridge.TokenCallback cb = piece -> {
            acc.write(piece, 0, piece.length);
            if (listener != null) {
                listener.onPartial(decodeUtf8Prefix(acc.toByteArray()));
            }
            return true;
        };
        byte[] grammar = grammarText != null ? grammarText.getBytes(StandardCharsets.UTF_8) : null;
        byte[] out = LlamaBridge.nativeGenerate(handle, roles, contents, grammar, maxTokens, temperature, cb);
        if (out == null) {
            throw new Exception("Ошибка генерации");
        }
        return new String(out, StandardCharsets.UTF_8).trim();
    }

    /** Decodes bytes as UTF-8, dropping an incomplete trailing character. */
    private static String decodeUtf8Prefix(byte[] b) {
        int end = b.length;
        int i = end - 1;
        int cont = 0;
        while (i >= 0 && (b[i] & 0xC0) == 0x80 && cont < 3) {
            i--;
            cont++;
        }
        if (i >= 0) {
            int lead = b[i] & 0xFF;
            int need = lead >= 0xF0 ? 3 : lead >= 0xE0 ? 2 : lead >= 0xC0 ? 1 : 0;
            if (need != cont) {
                end = i;
            }
        }
        return new String(b, 0, end, StandardCharsets.UTF_8);
    }

    private static String chatRemote(List<Msg> messages, boolean json, int maxTokens, float temperature) throws Exception {
        String base = remoteUrl().replaceAll("/+$", "");
        URL url = new URL(base + "/chat/completions");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(300000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        if (!TextUtils.isEmpty(remoteKey())) {
            c.setRequestProperty("Authorization", "Bearer " + remoteKey());
        }
        JSONObject body = new JSONObject();
        body.put("model", remoteModel());
        body.put("temperature", temperature);
        body.put("max_tokens", maxTokens);
        if (json) {
            body.put("response_format", new JSONObject().put("type", "json_object"));
        }
        JSONArray arr = new JSONArray();
        for (Msg m : messages) {
            arr.put(new JSONObject().put("role", m.role).put("content", m.content));
        }
        body.put("messages", arr);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while (is != null && (n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        String resp = bos.toString("UTF-8");
        if (code >= 400) {
            throw new Exception("Сервер модели ответил " + code + ": " + resp);
        }
        JSONObject obj = new JSONObject(resp);
        return obj.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim();
    }

    /** Frees the loaded model (e.g. when the user switches it). */
    public static void unload() {
        queue.postRunnable(() -> {
            if (handle != 0) {
                LlamaBridge.nativeFree(handle);
                handle = 0;
                loadedPath = null;
            }
        });
    }

    // ---- download ----

    public static boolean isDownloading() {
        return downloading;
    }

    public static void download(ModelInfo model, ProgressListener listener) {
        if (downloading) {
            return;
        }
        downloading = true;
        new Thread(() -> {
            String error = null;
            File part = new File(modelsDir(), model.id + ".part");
            try {
                long have = part.exists() ? part.length() : 0;
                HttpURLConnection c = (HttpURLConnection) new URL(model.url).openConnection();
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(20000);
                c.setReadTimeout(60000);
                if (have > 0) {
                    c.setRequestProperty("Range", "bytes=" + have + "-");
                }
                int code = c.getResponseCode();
                if (code != 200 && code != 206) {
                    throw new Exception("HTTP " + code);
                }
                if (code == 200) {
                    have = 0;
                }
                long length = -1;
                try {
                    length = Long.parseLong(c.getHeaderField("Content-Length"));
                } catch (Exception ignore) {
                }
                long total = length > 0 ? have + length : model.approxBytes;
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part, have > 0)) {
                    byte[] buf = new byte[256 * 1024];
                    int n;
                    long done = have;
                    long lastReport = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        if (listener != null && done - lastReport > 4_000_000) {
                            lastReport = done;
                            listener.onProgress(done, total);
                        }
                    }
                }
                File dst = model.file();
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
                if (!part.renameTo(dst)) {
                    throw new Exception("Не удалось сохранить файл");
                }
            } catch (Exception e) {
                FileLog.e(e);
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            } finally {
                downloading = false;
            }
            if (listener != null) {
                listener.onDone(error);
            }
        }, "comindModelDownload").start();
    }

    public static List<ModelInfo> downloadedModels() {
        List<ModelInfo> list = new ArrayList<>();
        for (ModelInfo m : MODELS) {
            if (m.isDownloaded()) {
                list.add(m);
            }
        }
        return list;
    }
}
