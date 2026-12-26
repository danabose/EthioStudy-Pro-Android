#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>
#include "llama.h"

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "EthioLlama", __VA_ARGS__)

namespace {
std::mutex g_mutex;
llama_model* g_model = nullptr;
llama_context* g_ctx = nullptr;
std::atomic<bool> g_stop{false};
std::atomic<bool> g_backend_ready{false};

void ensure_backend() {
    bool expected = false;
    if (g_backend_ready.compare_exchange_strong(expected, true)) llama_backend_init();
}
void free_locked() {
    if (g_ctx != nullptr) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model != nullptr) { llama_model_free(g_model); g_model = nullptr; }
}
void emit_bytes(JNIEnv* env, jobject cb, jmethodID m, const char* data, int len) {
    if (len <= 0 || cb == nullptr || m == nullptr) return;
    jbyteArray arr = env->NewByteArray(len);
    if (arr == nullptr) return;
    env->SetByteArrayRegion(arr, 0, len, reinterpret_cast<const jbyte*>(data));
    env->CallVoidMethod(cb, m, arr);
    env->DeleteLocalRef(arr);
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_et_tanahike_ethiostudy_ai_LlamaEngine_nativeLoadModel(
    JNIEnv* env, jobject, jstring jpath, jint n_ctx, jint n_threads
) {
    const char* cp = env->GetStringUTFChars(jpath, nullptr);
    if (cp == nullptr) return JNI_FALSE;
    std::string path(cp);
    env->ReleaseStringUTFChars(jpath, cp);
    std::lock_guard<std::mutex> lock(g_mutex);
    ensure_backend(); free_locked();
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(path.c_str(), mp);
    if (!g_model) { LOGE("Model load failed: %s", path.c_str()); return JNI_FALSE; }
    llama_context_params cpms = llama_context_default_params();
    cpms.n_ctx = static_cast<uint32_t>(n_ctx > 512 ? n_ctx : 2048);
    cpms.n_batch = 512;
    cpms.n_threads = n_threads > 0 ? n_threads : 4;
    cpms.n_threads_batch = cpms.n_threads;
    g_ctx = llama_init_from_model(g_model, cpms);
    if (!g_ctx) { free_locked(); return JNI_FALSE; }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_et_tanahike_ethiostudy_ai_LlamaEngine_nativeUnloadModel(JNIEnv*, jobject) {
    g_stop.store(true); std::lock_guard<std::mutex> lock(g_mutex); free_locked();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_et_tanahike_ethiostudy_ai_LlamaEngine_nativeIsLoaded(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return (g_model && g_ctx) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_et_tanahike_ethiostudy_ai_LlamaEngine_nativeStop(JNIEnv*, jobject) { g_stop.store(true); }

extern "C" JNIEXPORT jint JNICALL
Java_et_tanahike_ethiostudy_ai_LlamaEngine_nativeGenerate(
    JNIEnv* env, jobject, jstring jprompt, jint max_tokens, jfloat temp, jobject cb
) {
    const char* cp = env->GetStringUTFChars(jprompt, nullptr);
    if (!cp) return -1;
    std::string prompt(cp);
    env->ReleaseStringUTFChars(jprompt, cp);

    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_model || !g_ctx) return -1;
    g_stop.store(false);
    const llama_vocab* vocab = llama_model_get_vocab(g_model);
    if (!vocab) return -2;
    llama_memory_clear(llama_get_memory(g_ctx), true);

    int32_t np = -llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, true, true);
    if (np <= 0) return -3;
    std::vector<llama_token> tokens(static_cast<size_t>(np));
    if (llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), tokens.data(), np, true, true) < 0) return -4;

    int32_t max_p = static_cast<int32_t>(llama_n_ctx(g_ctx)) - 64;
    if (static_cast<int32_t>(tokens.size()) > max_p && max_p > 64) tokens.erase(tokens.begin(), tokens.end() - max_p);

    for (int32_t off = 0; off < static_cast<int32_t>(tokens.size()); off += 512) {
        if (g_stop.load()) return 0;
        int32_t ch = std::min<int32_t>(512, static_cast<int32_t>(tokens.size()) - off);
        if (llama_decode(g_ctx, llama_batch_get_one(tokens.data() + off, ch)) != 0) return -5;
    }

    llama_sampler* smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.90f, 1));
    if (temp <= 0.01f) llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    else { llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp)); llama_sampler_chain_add(smpl, llama_sampler_init_dist(1337)); }

    jclass cls = env->GetObjectClass(cb);
    jmethodID onBytes = env->GetMethodID(cls, "onTokenBytes", "([B)V");
    env->DeleteLocalRef(cls);
    if (!onBytes) { llama_sampler_free(smpl); return -6; }

    int32_t gen = 0, limit = max_tokens > 0 ? max_tokens : 512;
    std::string tail; char piece[256];
    for (int32_t i = 0; i < limit; ++i) {
        if (g_stop.load()) break;
        llama_token tok = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, tok)) break;
        int n = llama_token_to_piece(vocab, tok, piece, sizeof(piece), 0, false);
        if (n > 0) {
            tail.append(piece, static_cast<size_t>(n));
            if (tail.find("<|im_end|>") != std::string::npos) break;
            if (tail.size() > 64) tail.erase(0, tail.size() - 64);
            emit_bytes(env, cb, onBytes, piece, n);
            if (env->ExceptionCheck()) { env->ExceptionClear(); break; }
            gen++;
        }
        if (llama_decode(g_ctx, llama_batch_get_one(&tok, 1)) != 0) break;
    }
    llama_sampler_free(smpl);
    return gen;
}
