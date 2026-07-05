#include <android/log.h>
#include <chrono>
#include <jni.h>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define TAG "LlmNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

struct LlmHandle {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    llama_sampler *sampler = nullptr;
    int n_threads = 4;
    std::mutex infer_mutex;
};

static std::string jstring_to_std(JNIEnv *env, jstring src) {
    if (src == nullptr) return {};
    const char *utf = env->GetStringUTFChars(src, nullptr);
    std::string out(utf ? utf : "");
    if (utf) env->ReleaseStringUTFChars(src, utf);
    return out;
}

static jstring std_to_jstring(JNIEnv *env, const std::string &src) {
    return env->NewStringUTF(src.c_str());
}

static llama_sampler *create_sampler() {
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler *chain = llama_sampler_chain_init(sparams);
    if (chain == nullptr) return nullptr;
    // 不使用 GBNF：Qwen BPE token 与字符级 grammar 不兼容，会在 accept 时崩溃
    llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    return chain;
}

static std::string run_generation(LlmHandle *handle, const std::string &prompt, int max_tokens) {
    llama_memory_clear(llama_get_memory(handle->ctx), true);
    llama_sampler_reset(handle->sampler);

    const llama_vocab *vocab = llama_model_get_vocab(handle->model);

    std::vector<llama_token> tokens(2048);
    const int n_prompt = llama_tokenize(
        vocab, prompt.c_str(), static_cast<int>(prompt.size()),
        tokens.data(), static_cast<int>(tokens.size()), true, true);
    if (n_prompt < 0) {
        LOGE("tokenize failed");
        return {};
    }
    tokens.resize(static_cast<size_t>(n_prompt));

    llama_batch batch = llama_batch_get_one(tokens.data(), n_prompt);
    if (llama_decode(handle->ctx, batch) != 0) {
        LOGE("decode prompt failed");
        return {};
    }

    std::string response;
    response.reserve(512);

    auto is_json_complete = [](const std::string &s) -> bool {
        if (s.find('{') == std::string::npos) return false;
        int depth = 0;
        for (char c : s) {
            if (c == '{') depth++;
            else if (c == '}') depth--;
            if (depth == 0 && s.find('{') != std::string::npos) return true;
        }
        return false;
    };

    for (int i = 0; i < max_tokens; ++i) {
        llama_token id = llama_sampler_sample(handle->sampler, handle->ctx, -1);
        llama_sampler_accept(handle->sampler, id);

        if (llama_vocab_is_eog(vocab, id)) break;

        char piece[256];
        const int n_piece = llama_token_to_piece(vocab, id, piece, sizeof(piece), 0, true);
        if (n_piece > 0) response.append(piece, static_cast<size_t>(n_piece));

        if (is_json_complete(response)) break;

        batch = llama_batch_get_one(&id, 1);
        if (llama_decode(handle->ctx, batch) != 0) break;
    }

    return response;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_xmobile_agent_planner_LocalLlmNative_nativeInit(
    JNIEnv *env, jobject /*thiz*/, jstring jModelPath, jint jThreads) {
    const std::string model_path = jstring_to_std(env, jModelPath);
    if (model_path.empty()) {
        LOGE("model path empty");
        return 0;
    }

    llama_backend_init();

    llama_model_params mparams = llama_model_default_params();
    mparams.use_mmap = true;

    llama_model *model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (model == nullptr) {
        LOGE("failed to load model: %s", model_path.c_str());
        llama_backend_free();
        return 0;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = 512;
    cparams.n_batch = 512;
    cparams.n_ubatch = 512;
    cparams.n_threads = jThreads > 0 ? jThreads : 4;
    cparams.n_threads_batch = cparams.n_threads;
    // CPU-only Android：禁用 Flash Attention 与 KV 量化，避免 RMS norm NaN 崩溃
    cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;

    llama_context *ctx = llama_init_from_model(model, cparams);
    if (ctx == nullptr) {
        LOGE("failed to create llama context");
        llama_model_free(model);
        llama_backend_free();
        return 0;
    }

    auto *handle = new LlmHandle();
    handle->model = model;
    handle->ctx = ctx;
    handle->n_threads = cparams.n_threads;
    handle->sampler = create_sampler();

    LOGI("model loaded, threads=%d, n_ctx=512, mmap=1", handle->n_threads);
    return reinterpret_cast<jlong>(handle);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_xmobile_agent_planner_LocalLlmNative_nativeInfer(
    JNIEnv *env, jobject /*thiz*/, jlong jHandle, jstring jPrompt, jint jMaxTokens) {
    auto *handle = reinterpret_cast<LlmHandle *>(jHandle);
    if (handle == nullptr || handle->ctx == nullptr || handle->model == nullptr) {
        LOGE("invalid handle");
        return std_to_jstring(env, "");
    }

    const std::string prompt = jstring_to_std(env, jPrompt);
    const int max_tokens = jMaxTokens > 0 ? jMaxTokens : 96;

    LOGI("infer start, prompt=%zu chars, max_tokens=%d", prompt.size(), max_tokens);
    const auto t0 = std::chrono::steady_clock::now();

    std::lock_guard<std::mutex> lock(handle->infer_mutex);
    const std::string response = run_generation(handle, prompt, max_tokens);

    const auto t1 = std::chrono::steady_clock::now();
    LOGI("done: %zu chars in %lldms",
         response.size(),
         static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count()));
    return std_to_jstring(env, response);
}

extern "C" JNIEXPORT void JNICALL
Java_com_xmobile_agent_planner_LocalLlmNative_nativeWarmup(
    JNIEnv *env, jobject /*thiz*/, jlong jHandle) {
    auto *handle = reinterpret_cast<LlmHandle *>(jHandle);
    if (handle == nullptr || handle->ctx == nullptr) return;

    const char *warmup_prompt =
        "<|im_start|>system\nJSON only\n"
        "<|im_start|>user\n输出JSON:{\"steps\":[]}\n"
        "<|im_start|>assistant\n";

    LOGI("warmup infer…");
    {
        std::lock_guard<std::mutex> lock(handle->infer_mutex);
        run_generation(handle, warmup_prompt, 8);
    }
    LOGI("warmup done");
}

extern "C" JNIEXPORT void JNICALL
Java_com_xmobile_agent_planner_LocalLlmNative_nativeRelease(
    JNIEnv * /*env*/, jobject /*thiz*/, jlong jHandle) {
    auto *handle = reinterpret_cast<LlmHandle *>(jHandle);
    if (handle == nullptr) return;

    if (handle->sampler) {
        llama_sampler_free(handle->sampler);
        handle->sampler = nullptr;
    }
    if (handle->ctx) {
        llama_free(handle->ctx);
        handle->ctx = nullptr;
    }
    if (handle->model) {
        llama_model_free(handle->model);
        handle->model = nullptr;
    }
    llama_backend_free();
    delete handle;
    LOGI("released");
}
