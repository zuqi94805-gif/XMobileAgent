#include <android/log.h>
#include <chrono>
#include <jni.h>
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
    llama_model *model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (model == nullptr) {
        LOGE("failed to load model: %s", model_path.c_str());
        llama_backend_free();
        return 0;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = 512;
    cparams.n_threads = jThreads > 0 ? jThreads : 4;
    cparams.n_threads_batch = cparams.n_threads;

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

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    handle->sampler = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(handle->sampler, llama_sampler_init_greedy());

    LOGI("model loaded, threads=%d", handle->n_threads);
    return reinterpret_cast<jlong>(handle);
}

static bool is_json_complete(const std::string &s) {
    if (s.find('{') == std::string::npos) return false;
    int depth = 0;
    for (char c : s) {
        if (c == '{') depth++;
        else if (c == '}') depth--;
        if (depth == 0 && s.find('{') != std::string::npos) return true;
    }
    return false;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_xmobile_agent_planner_LocalLlmNative_nativeInfer(
    JNIEnv *env, jobject /*thiz*/, jlong jHandle, jstring jPrompt, jint jMaxTokens) {
    auto *handle = reinterpret_cast<LlmHandle *>(jHandle);
    if (handle == nullptr || handle->ctx == nullptr || handle->model == nullptr) {
        LOGE("invalid handle");
        return std_to_jstring(env, "");
    }

    llama_memory_clear(llama_get_memory(handle->ctx), true);

    const std::string prompt = jstring_to_std(env, jPrompt);
    const int max_tokens = jMaxTokens > 0 ? jMaxTokens : 128;

    LOGI("infer start, prompt=%zu chars, max_tokens=%d", prompt.size(), max_tokens);
    const auto t0 = std::chrono::steady_clock::now();

    const llama_vocab *vocab = llama_model_get_vocab(handle->model);

    std::vector<llama_token> tokens(4096);
    const int n_prompt = llama_tokenize(
        vocab, prompt.c_str(), static_cast<int>(prompt.size()),
        tokens.data(), static_cast<int>(tokens.size()), true, true);
    if (n_prompt < 0) {
        LOGE("tokenize failed");
        return std_to_jstring(env, "");
    }
    tokens.resize(static_cast<size_t>(n_prompt));
    LOGI("prompt tokens=%d, prefill…", n_prompt);

    llama_batch batch = llama_batch_get_one(tokens.data(), n_prompt);
    if (llama_decode(handle->ctx, batch) != 0) {
        LOGE("decode prompt failed");
        return std_to_jstring(env, "");
    }

    const auto t1 = std::chrono::steady_clock::now();
    LOGI("prefill done in %lldms, generating…",
         static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count()));

    std::string response;
    response.reserve(512);

    for (int i = 0; i < max_tokens; ++i) {
        llama_token id = llama_sampler_sample(handle->sampler, handle->ctx, -1);
        llama_sampler_accept(handle->sampler, id);

        if (llama_vocab_is_eog(vocab, id)) break;

        char piece[256];
        const int n_piece = llama_token_to_piece(vocab, id, piece, sizeof(piece), 0, true);
        if (n_piece > 0) response.append(piece, static_cast<size_t>(n_piece));

        if ((i + 1) % 16 == 0) {
            LOGI("generated %d tokens, %zu chars…", i + 1, response.size());
        }

        if (is_json_complete(response)) {
            LOGI("JSON complete at token %d", i + 1);
            break;
        }

        batch = llama_batch_get_one(&id, 1);
        if (llama_decode(handle->ctx, batch) != 0) {
            LOGE("decode token failed at %d", i);
            break;
        }
    }

    const auto t2 = std::chrono::steady_clock::now();
    LOGI("done: %zu chars in %lldms",
         response.size(),
         static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(t2 - t0).count()));
    return std_to_jstring(env, response);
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
