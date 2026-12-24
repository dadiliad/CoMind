// CoMind: minimal JNI bridge to llama.cpp for on-device chat completion.
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <string>
#include <vector>

#include "llama.h"

#pragma clang diagnostic ignored "-Wdeprecated-declarations"

#define TAG "comind_llm"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct Handle {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    std::string tmpl;
    std::atomic<bool> cancel{false};
    // Tokens currently held in the KV cache (prompt + generated), to reuse the common prefix next time.
    std::vector<llama_token> cached;
};

std::atomic<bool> g_backend_ready{false};

void log_cb(ggml_log_level level, const char *text, void *) {
    if (level >= GGML_LOG_LEVEL_WARN) {
        __android_log_print(level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN, TAG, "%s", text);
    }
}

std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return {};
    // Java strings are passed as UTF-8 byte arrays to keep emoji intact.
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string r(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

std::string jbytes(JNIEnv *env, jbyteArray a) {
    if (!a) return {};
    jsize n = env->GetArrayLength(a);
    std::string r(static_cast<size_t>(n), '\0');
    env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte *>(&r[0]));
    return r;
}

jbyteArray to_bytes(JNIEnv *env, const std::string &s) {
    jbyteArray a = env->NewByteArray(static_cast<jsize>(s.size()));
    env->SetByteArrayRegion(a, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    return a;
}

std::string apply_template(Handle *h, const std::vector<std::string> &roles, const std::vector<std::string> &contents) {
    std::vector<llama_chat_message> msgs(roles.size());
    for (size_t i = 0; i < roles.size(); i++) {
        msgs[i].role = roles[i].c_str();
        msgs[i].content = contents[i].c_str();
    }
    const char *tmpl = h->tmpl.empty() ? nullptr : h->tmpl.c_str();
    std::vector<char> buf(16384);
    int32_t n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
    if (n > (int32_t) buf.size()) {
        buf.resize(n + 1);
        n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, buf.data(), (int32_t) buf.size());
    }
    if (n < 0) {
        // Unknown template: fall back to ChatML, which Qwen and many others use.
        std::string out;
        for (size_t i = 0; i < roles.size(); i++) {
            out += "<|im_start|>" + roles[i] + "\n" + contents[i] + "<|im_end|>\n";
        }
        out += "<|im_start|>assistant\n";
        return out;
    }
    return std::string(buf.data(), n);
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_comind_ai_LlamaBridge_nativeLoad(JNIEnv *env, jclass, jstring jpath, jint n_ctx, jint n_threads) {
    if (!g_backend_ready.exchange(true)) {
        llama_log_set(log_cb, nullptr);
        llama_backend_init();
    }
    std::string path = jstr(env, jpath);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    llama_model *model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) {
        LOGE("failed to load model %s", path.c_str());
        return 0;
    }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = n_ctx > 0 ? (uint32_t) n_ctx : 4096;
    cp.n_batch = 512;
    cp.n_threads = n_threads > 0 ? n_threads : 4;
    cp.n_threads_batch = cp.n_threads;
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        LOGE("failed to create context");
        llama_model_free(model);
        return 0;
    }
    auto *h = new Handle();
    h->model = model;
    h->ctx = ctx;
    h->vocab = llama_model_get_vocab(model);
    const char *t = llama_model_chat_template(model, nullptr);
    if (t) h->tmpl = t;
    LOGI("model loaded: ctx=%u threads=%d", cp.n_ctx, cp.n_threads);
    return reinterpret_cast<jlong>(h);
}

JNIEXPORT void JNICALL
Java_com_comind_ai_LlamaBridge_nativeFree(JNIEnv *, jclass, jlong ptr) {
    auto *h = reinterpret_cast<Handle *>(ptr);
    if (!h) return;
    if (h->ctx) llama_free(h->ctx);
    if (h->model) llama_model_free(h->model);
    delete h;
}

JNIEXPORT void JNICALL
Java_com_comind_ai_LlamaBridge_nativeCancel(JNIEnv *, jclass, jlong ptr) {
    auto *h = reinterpret_cast<Handle *>(ptr);
    if (h) h->cancel = true;
}

/**
 * Runs one chat completion. roles/contents are UTF-8 byte arrays. grammar is a GBNF string or null.
 * The callback object must have "boolean onToken(byte[])": returning false stops generation.
 * Returns the whole generated text as UTF-8 bytes, or null on error.
 */
JNIEXPORT jbyteArray JNICALL
Java_com_comind_ai_LlamaBridge_nativeGenerate(JNIEnv *env, jclass, jlong ptr, jobjectArray jroles,
                                             jobjectArray jcontents, jbyteArray jgrammar, jint max_tokens,
                                             jfloat temperature, jobject callback) {
    auto *h = reinterpret_cast<Handle *>(ptr);
    if (!h) return nullptr;
    h->cancel = false;

    std::vector<std::string> roles, contents;
    jsize n = env->GetArrayLength(jroles);
    for (jsize i = 0; i < n; i++) {
        auto r = (jbyteArray) env->GetObjectArrayElement(jroles, i);
        auto c = (jbyteArray) env->GetObjectArrayElement(jcontents, i);
        roles.push_back(jbytes(env, r));
        contents.push_back(jbytes(env, c));
        env->DeleteLocalRef(r);
        env->DeleteLocalRef(c);
    }
    std::string prompt = apply_template(h, roles, contents);
    std::string grammar = jbytes(env, jgrammar);

    // Tokenize the prompt.
    int32_t n_prompt = -llama_tokenize(h->vocab, prompt.c_str(), (int32_t) prompt.size(), nullptr, 0, true, true);
    std::vector<llama_token> tokens(n_prompt > 0 ? n_prompt : 0);
    if (n_prompt <= 0 ||
        llama_tokenize(h->vocab, prompt.c_str(), (int32_t) prompt.size(), tokens.data(), n_prompt, true, true) < 0) {
        LOGE("tokenize failed");
        return nullptr;
    }
    const uint32_t n_ctx = llama_n_ctx(h->ctx);
    if ((uint32_t) tokens.size() + (uint32_t) max_tokens >= n_ctx) {
        // Keep the end of the conversation if it does not fit.
        size_t keep = n_ctx > (uint32_t) max_tokens + 8 ? n_ctx - max_tokens - 8 : n_ctx / 2;
        tokens.erase(tokens.begin(), tokens.end() - (long) keep);
    }

    // Reuse the KV cache for the prefix shared with the previous call (system prompt, earlier turns).
    llama_memory_t mem = llama_get_memory(h->ctx);
    size_t n_common = 0;
    while (n_common < h->cached.size() && n_common < tokens.size() && h->cached[n_common] == tokens[n_common]) {
        n_common++;
    }
    if (n_common >= tokens.size()) {
        n_common = tokens.size() - 1; // at least one token must be decoded to get logits
    }
    if (n_common == 0 || !llama_memory_seq_rm(mem, 0, (llama_pos) n_common, -1)) {
        llama_memory_clear(mem, true);
        n_common = 0;
    }
    h->cached.assign(tokens.begin(), tokens.begin() + (long) n_common);
    LOGI("prompt %zu tokens, %zu reused from cache", tokens.size(), n_common);

    // Prompt in batches.
    const int32_t n_batch = 512;
    for (size_t i = n_common; i < tokens.size(); i += n_batch) {
        int32_t cnt = (int32_t) std::min<size_t>(n_batch, tokens.size() - i);
        if (llama_decode(h->ctx, llama_batch_get_one(tokens.data() + i, cnt)) != 0) {
            LOGE("decode prompt failed");
            llama_memory_clear(mem, true);
            h->cached.clear();
            return nullptr;
        }
        h->cached.insert(h->cached.end(), tokens.begin() + (long) i, tokens.begin() + (long) i + cnt);
        if (h->cancel) return nullptr;
    }

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (!grammar.empty()) {
        llama_sampler *g = llama_sampler_init_grammar(h->vocab, grammar.c_str(), "root");
        if (g) {
            llama_sampler_chain_add(smpl, g);
        } else {
            LOGE("grammar failed to parse, generating without it");
        }
    }
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_min_p(0.05f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    jmethodID on_token = nullptr;
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        on_token = env->GetMethodID(cls, "onToken", "([B)Z");
        env->DeleteLocalRef(cls);
    }

    std::string out;
    char piece[256];
    for (int i = 0; i < max_tokens && !h->cancel; i++) {
        llama_token tok = llama_sampler_sample(smpl, h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, tok)) break;
        int32_t len = llama_token_to_piece(h->vocab, tok, piece, sizeof(piece), 0, false);
        if (len > 0) {
            std::string p(piece, len);
            out += p;
            if (on_token) {
                jbyteArray b = to_bytes(env, p);
                jboolean go = env->CallBooleanMethod(callback, on_token, b);
                env->DeleteLocalRef(b);
                if (env->ExceptionCheck() || !go) break;
            }
        }
        llama_token next = tok;
        if (llama_decode(h->ctx, llama_batch_get_one(&next, 1)) != 0) {
            LOGE("decode failed");
            llama_memory_clear(mem, true);
            h->cached.clear();
            break;
        }
        h->cached.push_back(next);
    }
    llama_sampler_free(smpl);
    return to_bytes(env, out);
}

} // extern "C"
