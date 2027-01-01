/*
 * cmix_jni.cpp — cmix JNI 桥接
 *
 * 重实现 runner.cpp 的压缩/解压逻辑，加上 JNI 进度回调
 * 不修改 cmix 原始源码
 *
 * cmix v21 — context mixing + LSTM 神经网络
 * 编译标志: -DNDEBUG -O2 -std=c++14 -fPIC
 */
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <string>
#include <vector>
#include <fstream>
#include <algorithm>
#include <signal.h>
#include <setjmp.h>

#define TAG "PigPressCmix"
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#include "preprocess/preprocessor.h"
#include "coder/encoder.h"
#include "coder/decoder.h"
#include "predictor.h"

/* ============================================================
 * 全局变量 — cmix 的 fxcmv1.cpp 需要这个
 * ============================================================ */
char* dictionary_path = NULL;

/* ============================================================
 * 信号恢复 — 防止 native 崩溃直接杀进程
 * ============================================================ */
static sigjmp_buf g_cmix_jmp;
static volatile sig_atomic_t g_cmix_active = 0;

static void cmix_crash_handler(int sig) {
    if (g_cmix_active) {
        LOGE("cmix 捕获信号 %d, 正在恢复...", sig);
        siglongjmp(g_cmix_jmp, sig);
    }
    _exit(1);
}

/* ============================================================
 * 进度回调辅助
 * ============================================================ */
typedef struct {
    JavaVM* vm;
    jobject callback_ref;
    jmethodID on_progress;
} CallbackContext;

static void report_progress(CallbackContext* ctx, long long current, long long total) {
    if (!ctx || !ctx->callback_ref || total <= 0) return;
    JNIEnv* env = nullptr;
    int attached = 0;
    if (ctx->vm->GetEnv((void**)&env, JNI_VERSION_1_6) != JNI_OK) {
        if (ctx->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = 1;
    }
    int percent = (int)(current * 100 / total);
    if (percent > 100) percent = 100;
    env->CallVoidMethod(ctx->callback_ref, ctx->on_progress,
                        (jlong)current, (jlong)total,
                        env->NewStringUTF(std::to_string(percent).c_str()));
    if (attached) ctx->vm->DetachCurrentThread();
}

/* ============================================================
 * cmix 头部读写 — 5 bytes 长度 + 可选 32 bytes vocab bitmap
 * ============================================================ */
static const int kMinVocabFileSize = 10000;

static void WriteHeader(unsigned long long length, const std::vector<bool>& vocab,
                        bool dictionary_used, std::ofstream* os) {
    for (int i = 4; i >= 0; --i) {
        char c = length >> (8 * i);
        if (i == 4) {
            c &= 0x7F;
            if (dictionary_used) c |= 0x80;
        }
        os->put(c);
    }
    if (length < kMinVocabFileSize) return;
    for (int i = 0; i < 32; ++i) {
        unsigned char c = 0;
        for (int j = 0; j < 8; ++j) {
            if (vocab[i * 8 + j]) c += 1 << j;
        }
        os->put(c);
    }
}

static void ReadHeader(std::ifstream* is, unsigned long long* length,
                       bool* dictionary_used, std::vector<bool>* vocab) {
    *length = 0;
    for (int i = 0; i <= 4; ++i) {
        *length <<= 8;
        unsigned char c = is->get();
        if (i == 0) {
            if (c & 0x80) *dictionary_used = true;
            else *dictionary_used = false;
            c &= 0x7F;
        }
        *length += c;
    }
    if (*length == 0) return;
    if (*length < kMinVocabFileSize) {
        std::fill(vocab->begin(), vocab->end(), true);
        return;
    }
    for (int i = 0; i < 32; ++i) {
        unsigned char c = is->get();
        for (int j = 0; j < 8; ++j) {
            if (c & (1 << j)) (*vocab)[i * 8 + j] = true;
        }
    }
}

static void ExtractVocab(unsigned long long input_bytes, std::ifstream* is,
                         std::vector<bool>* vocab) {
    for (unsigned long long pos = 0; pos < input_bytes; ++pos) {
        unsigned char c = is->get();
        (*vocab)[c] = true;
    }
}

/* ============================================================
 * 压缩核心 — 带进度回调
 * ============================================================ */
static void CompressWithProgress(unsigned long long input_bytes,
        std::ifstream* is, std::ofstream* os,
        unsigned long long* output_bytes, Predictor* p,
        CallbackContext* cb) {
    Encoder e(os, p);
    unsigned long long progress_step = 1 + (input_bytes / 100);
    unsigned long long last_reported = 0;
    for (unsigned long long pos = 0; pos < input_bytes; ++pos) {
        char c = is->get();
        for (int j = 7; j >= 0; --j) {
            e.Encode((c >> j) & 1);
        }
        if (pos - last_reported >= progress_step || pos + 1 == input_bytes) {
            report_progress(cb, pos + 1, input_bytes);
            last_reported = pos;
        }
    }
    e.Flush();
    *output_bytes = os->tellp();
}

/* ============================================================
 * 解压核心 — 带进度回调
 * ============================================================ */
static void DecompressWithProgress(unsigned long long output_length,
        std::ifstream* is, std::ofstream* os, Predictor* p,
        CallbackContext* cb) {
    Decoder d(is, p);
    unsigned long long progress_step = 1 + (output_length / 100);
    unsigned long long last_reported = 0;
    for (unsigned long long pos = 0; pos < output_length; ++pos) {
        int byte = 1;
        while (byte < 256) {
            byte += byte + d.Decode();
        }
        os->put(byte);
        if (pos - last_reported >= progress_step || pos + 1 == output_length) {
            report_progress(cb, pos + 1, output_length);
            last_reported = pos;
        }
    }
}

/* ============================================================
 * 压缩主流程
 * ============================================================ */
static int RunCompression(bool enable_preprocess, bool text_mode,
        const std::string& input_path, const std::string& temp_path,
        const std::string& output_path, FILE* dictionary,
        unsigned long long* input_bytes, unsigned long long* output_bytes,
        CallbackContext* cb) {
    LOGI("cmix 压缩开始: %s", input_path.c_str());
    
    FILE* data_in = fopen(input_path.c_str(), "rb");
    if (!data_in) { LOGE("无法打开输入文件"); return -1; }
    FILE* temp_out = fopen(temp_path.c_str(), "wb");
    if (!temp_out) { fclose(data_in); LOGE("无法创建临时文件"); return -2; }

    fseek(data_in, 0L, SEEK_END);
    *input_bytes = ftell(data_in);
    fseek(data_in, 0L, SEEK_SET);
    LOGI("输入大小: %llu bytes", *input_bytes);

    report_progress(cb, 0, *input_bytes);

    if (enable_preprocess) {
        LOGI("预处理中...");
        preprocessor::Encode(data_in, temp_out, text_mode, *input_bytes,
                             temp_path, dictionary);
    } else {
        preprocessor::NoPreprocess(data_in, temp_out, *input_bytes);
    }
    fclose(data_in);
    fclose(temp_out);

    std::ifstream temp_in(temp_path, std::ios::in | std::ios::binary);
    if (!temp_in.is_open()) return -3;
    std::ofstream data_out(output_path, std::ios::out | std::ios::binary);
    if (!data_out.is_open()) { temp_in.close(); return -4; }

    temp_in.seekg(0, std::ios::end);
    unsigned long long temp_bytes = temp_in.tellg();
    temp_in.seekg(0, std::ios::beg);
    LOGI("预处理后大小: %llu bytes", temp_bytes);

    std::vector<bool> vocab(256, false);
    if (temp_bytes < kMinVocabFileSize) {
        std::fill(vocab.begin(), vocab.end(), true);
    } else {
        ExtractVocab(temp_bytes, &temp_in, &vocab);
        temp_in.seekg(0, std::ios::beg);
    }

    WriteHeader(temp_bytes, vocab, dictionary != NULL, &data_out);
    LOGI("创建 Predictor (含 LSTM + 多模型)...");
    Predictor p(vocab);
    if (enable_preprocess) {
        LOGI("字典预训练...");
        preprocessor::Pretrain(&p, dictionary);
    }
    LOGI("开始算术编码...");
    CompressWithProgress(temp_bytes, &temp_in, &data_out, output_bytes, &p, cb);
    temp_in.close();
    data_out.close();
    remove(temp_path.c_str());
    LOGI("压缩完成: %llu -> %llu bytes", *input_bytes, *output_bytes);
    return 0;
}

/* ============================================================
 * 解压主流程
 * ============================================================ */
static int RunDecompression(const std::string& input_path,
        const std::string& temp_path, const std::string& output_path,
        FILE* dictionary, unsigned long long* input_bytes,
        unsigned long long* output_bytes, CallbackContext* cb) {
    LOGI("cmix 解压开始: %s", input_path.c_str());

    std::ifstream data_in(input_path, std::ios::in | std::ios::binary);
    if (!data_in.is_open()) { LOGE("无法打开输入文件"); return -1; }

    data_in.seekg(0, std::ios::end);
    *input_bytes = data_in.tellg();
    data_in.seekg(0, std::ios::beg);
    LOGI("输入大小: %llu bytes", *input_bytes);

    std::vector<bool> vocab(256, false);
    bool dictionary_used;
    ReadHeader(&data_in, output_bytes, &dictionary_used, &vocab);
    if (!dictionary_used && dictionary != NULL) {
        LOGE("文件未使用字典，但提供了字典"); return -2;
    }
    if (dictionary_used && dictionary == NULL) {
        LOGE("文件使用了字典，但未提供字典"); return -3;
    }
    LOGI("输出长度: %llu, 字典: %s", *output_bytes, dictionary_used ? "是" : "否");

    report_progress(cb, 0, *output_bytes);

    if (*output_bytes == 0) {
        // store 模式 (仅预处理，无压缩)
        data_in.close();
        FILE* in = fopen(input_path.c_str(), "rb");
        if (!in) return -4;
        FILE* data_out = fopen(output_path.c_str(), "wb");
        if (!data_out) { fclose(in); return -5; }
        fseek(in, 5L, SEEK_SET);
        preprocessor::Decode(in, data_out, dictionary);
        fseek(data_out, 0L, SEEK_END);
        *output_bytes = ftell(data_out);
        fclose(in);
        fclose(data_out);
        return 0;
    }

    LOGI("创建 Predictor...");
    Predictor p(vocab);
    if (dictionary_used) {
        LOGI("字典预训练...");
        preprocessor::Pretrain(&p, dictionary);
    }

    std::ofstream temp_out(temp_path, std::ios::out | std::ios::binary);
    if (!temp_out.is_open()) return -6;

    LOGI("开始算术解码...");
    DecompressWithProgress(*output_bytes, &data_in, &temp_out, &p, cb);
    data_in.close();
    temp_out.close();

    LOGI("后处理...");
    FILE* temp_in = fopen(temp_path.c_str(), "rb");
    if (!temp_in) return -7;
    FILE* data_out = fopen(output_path.c_str(), "wb");
    if (!data_out) { fclose(temp_in); return -8; }

    preprocessor::Decode(temp_in, data_out, dictionary);
    fseek(data_out, 0L, SEEK_END);
    *output_bytes = ftell(data_out);
    fclose(temp_in);
    fclose(data_out);
    remove(temp_path.c_str());
    LOGI("解压完成: %llu -> %llu bytes", *input_bytes, *output_bytes);
    return 0;
}

/* ============================================================
 * CallbackContext 初始化
 * ============================================================ */
static CallbackContext init_callback(JNIEnv* env, jobject callback) {
    CallbackContext ctx = {nullptr, nullptr, nullptr};
    if (!callback) return ctx;
    env->GetJavaVM(&ctx.vm);
    ctx.callback_ref = env->NewGlobalRef(callback);
    jclass cls = env->GetObjectClass(callback);
    ctx.on_progress = env->GetMethodID(cls, "onProgress", "(JJLjava/lang/String;)V");
    env->DeleteLocalRef(cls);
    return ctx;
}

static void cleanup_callback(JNIEnv* env, CallbackContext* ctx) {
    if (ctx && ctx->callback_ref) {
        env->DeleteGlobalRef(ctx->callback_ref);
        ctx->callback_ref = nullptr;
    }
}

/* ============================================================
 * JNI: cmix 压缩
 * ============================================================ */
extern "C" JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_cmixCompress(JNIEnv* env, jclass cls,
        jstring inputPath, jstring outputPath, jstring dictionaryPath,
        jboolean usePreprocess, jobject callback) {

    const char* in_path = env->GetStringUTFChars(inputPath, nullptr);
    const char* out_path = env->GetStringUTFChars(outputPath, nullptr);
    const char* dict_path = dictionaryPath ? env->GetStringUTFChars(dictionaryPath, nullptr) : nullptr;

    // 设置信号恢复
    struct sigaction old_sa, new_sa;
    new_sa.sa_handler = cmix_crash_handler;
    sigemptyset(&new_sa.sa_mask);
    new_sa.sa_flags = 0;
    sigaction(SIGSEGV, &new_sa, &old_sa);
    sigaction(SIGABRT, &new_sa, nullptr);

    g_cmix_active = 1;
    int ret = 0;
    if (sigsetjmp(g_cmix_jmp, 1) == 0) {
        FILE* dictionary = nullptr;
        if (dict_path) {
            dictionary = fopen(dict_path, "rb");
            if (dictionary) {
                dictionary_path = (char*)dict_path;
                LOGI("使用字典: %s", dict_path);
            }
        }

        std::string temp_path = std::string(out_path) + ".cmix_temp";
        unsigned long long input_bytes = 0, output_bytes = 0;
        CallbackContext cb = init_callback(env, callback);

        ret = RunCompression(usePreprocess, false, in_path, temp_path,
                             out_path, dictionary, &input_bytes, &output_bytes, &cb);

        cleanup_callback(env, &cb);
        if (dictionary) fclose(dictionary);
    } else {
        LOGE("cmix 压缩过程中崩溃，已恢复");
        ret = -99;
    }

    g_cmix_active = 0;
    sigaction(SIGSEGV, &old_sa, nullptr);

    env->ReleaseStringUTFChars(inputPath, in_path);
    env->ReleaseStringUTFChars(outputPath, out_path);
    if (dict_path) env->ReleaseStringUTFChars(dictionaryPath, dict_path);
    dictionary_path = NULL;
    return ret;
}

/* ============================================================
 * JNI: cmix 解压
 * ============================================================ */
extern "C" JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_cmixDecompress(JNIEnv* env, jclass cls,
        jstring inputPath, jstring outputPath, jstring dictionaryPath,
        jobject callback) {

    const char* in_path = env->GetStringUTFChars(inputPath, nullptr);
    const char* out_path = env->GetStringUTFChars(outputPath, nullptr);
    const char* dict_path = dictionaryPath ? env->GetStringUTFChars(dictionaryPath, nullptr) : nullptr;

    struct sigaction old_sa, new_sa;
    new_sa.sa_handler = cmix_crash_handler;
    sigemptyset(&new_sa.sa_mask);
    new_sa.sa_flags = 0;
    sigaction(SIGSEGV, &new_sa, &old_sa);
    sigaction(SIGABRT, &new_sa, nullptr);

    g_cmix_active = 1;
    int ret = 0;
    if (sigsetjmp(g_cmix_jmp, 1) == 0) {
        FILE* dictionary = nullptr;
        if (dict_path) {
            dictionary = fopen(dict_path, "rb");
            if (dictionary) {
                dictionary_path = (char*)dict_path;
                LOGI("使用字典: %s", dict_path);
            }
        }

        std::string temp_path = std::string(out_path) + ".cmix_temp";
        unsigned long long input_bytes = 0, output_bytes = 0;
        CallbackContext cb = init_callback(env, callback);

        ret = RunDecompression(in_path, temp_path, out_path,
                               dictionary, &input_bytes, &output_bytes, &cb);

        cleanup_callback(env, &cb);
        if (dictionary) fclose(dictionary);
    } else {
        LOGE("cmix 解压过程中崩溃，已恢复");
        ret = -99;
    }

    g_cmix_active = 0;
    sigaction(SIGSEGV, &old_sa, nullptr);

    env->ReleaseStringUTFChars(inputPath, in_path);
    env->ReleaseStringUTFChars(outputPath, out_path);
    if (dict_path) env->ReleaseStringUTFChars(dictionaryPath, dict_path);
    dictionary_path = NULL;
    return ret;
}

/* ============================================================
 * JNI: cmix 版本
 * ============================================================ */
extern "C" JNIEXPORT jstring JNICALL
Java_com_pigpress_core_media_NativeLib_cmixVersion(JNIEnv* env, jclass cls) {
    return env->NewStringUTF("cmix v21 (context mixing + LSTM)");
}
