/*
 * zpaq_jni.cpp — ZPAQ JNI 桥接
 *
 * 提供 compress / decompress JNI 接口
 * 使用 libzpaq 库的 C++ API
 *
 * 编译标志: -DNOJIT -Dunix (ARM64, 无 x86 JIT)
 */
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <string>
#include <stdexcept>
#include <signal.h>
#include <setjmp.h>

#define TAG "PigPressZPAQ"
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#include "libzpaq.h"

/* ============================================================
 * libzpaq::error 实现 — 抛 C++ 异常
 * ============================================================ */
namespace libzpaq {
    void error(const char* msg) {
        LOGE("libzpaq error: %s", msg);
        throw std::runtime_error(msg);
    }
}

/* ============================================================
 * 文件 Reader — 实现 libzpaq::Reader
 * 带进度回调 (方向标签 + 实时速度 + ETA + 时间节流)
 * 取消: g_zpaq_cancel 置位后抛异常，由 JNI catch 统一清理
 * ============================================================ */
static volatile sig_atomic_t g_zpaq_cancel = 0;

static long long now_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

class FileReader : public libzpaq::Reader {
    FILE* f;
    long total_size;
    long bytes_read;
    /* JNI 回调 */
    JNIEnv* env;
    jobject callback_ref;
    jmethodID onProgress_mid;
    bool has_callback;
    /* 方向 ("压缩"/"解压") + 测速 */
    const char* direction;
    long long start_ms;
    long long last_report_ms;
public:
    FileReader(FILE* f, long total_size, JNIEnv* env, jobject callback, const char* dir)
        : f(f), total_size(total_size), bytes_read(0),
          env(env), has_callback(callback != nullptr),
          direction(dir), start_ms(now_ms()), last_report_ms(0) {
        if (has_callback) {
            callback_ref = env->NewGlobalRef(callback);
            jclass cls = env->GetObjectClass(callback);
            onProgress_mid = env->GetMethodID(cls, "onProgress", "(JJLjava/lang/String;)V");
            env->DeleteLocalRef(cls);
        }
    }

    ~FileReader() {
        if (has_callback && callback_ref) {
            env->DeleteGlobalRef(callback_ref);
        }
    }

    int get() override {
        if (g_zpaq_cancel) throw std::runtime_error("__CANCELLED__");
        int c = fgetc(f);
        if (c != EOF) {
            bytes_read++;
            reportProgress();
        }
        return c;
    }

    int read(char* buf, int n) override {
        if (g_zpaq_cancel) throw std::runtime_error("__CANCELLED__");
        int r = fread(buf, 1, n, f);
        bytes_read += r;
        reportProgress();
        return r;
    }

private:
    void reportProgress() {
        if (!has_callback || !onProgress_mid) return;
        /* 256KB 对齐的 cheap gate — 每字节调用时几乎零开销 */
        if ((bytes_read & 0x3FFFF) != 0 && bytes_read < total_size) return;
        /* 时间节流: 最多 ~1 条/秒，完成为必报 */
        long long now = now_ms();
        if (now - last_report_ms < 1000 && bytes_read < total_size) return;
        last_report_ms = now;

        double elapsed = (now - start_ms) / 1000.0;
        double speed_mb = elapsed > 0.1 ? bytes_read / 1048576.0 / elapsed : 0;

        char msg[160];
        if (total_size > 0 && elapsed > 2.0 && speed_mb > 0.01) {
            long long eta_s = (long long)((total_size - bytes_read) / 1048576.0 / speed_mb);
            if (eta_s >= 0 && eta_s < 86400)
                snprintf(msg, sizeof(msg), "ZPAQ %s中 | %.1f MB/s | 预计剩余 %lld:%02lld",
                         direction, speed_mb, eta_s / 60, eta_s % 60);
            else
                snprintf(msg, sizeof(msg), "ZPAQ %s中 | %.1f MB/s", direction, speed_mb);
        } else {
            snprintf(msg, sizeof(msg), "ZPAQ %s中 | %.1f MB/s", direction, speed_mb);
        }

        jclass cls = env->GetObjectClass(callback_ref);
        if (cls) {
            jstring jmsg = env->NewStringUTF(msg);
            env->CallVoidMethod(callback_ref, onProgress_mid,
                (jlong)bytes_read, (jlong)total_size, jmsg);
            env->DeleteLocalRef(jmsg);
            env->DeleteLocalRef(cls);
        }
    }
};

/* ============================================================
 * 文件 Writer — 实现 libzpaq::Writer
 * ============================================================ */
class FileWriter : public libzpaq::Writer {
    FILE* f;
public:
    FileWriter(FILE* f) : f(f) {}

    void put(int c) override {
        fputc(c, f);
    }

    void write(const char* buf, int n) override {
        fwrite(buf, 1, n, f);
    }
};

/* ============================================================
 * SIGSEGV 恢复 (与 pigpress_jni.c 相同策略)
 * ============================================================ */
static sigjmp_buf g_zpaq_jmp;
static volatile sig_atomic_t g_zpaq_active = 0;

static void zpaq_crash_handler(int sig) {
    if (g_zpaq_active) {
        LOGE("ZPAQ 捕获信号 %d, 恢复中...", sig);
        siglongjmp(g_zpaq_jmp, sig);
    }
    signal(sig, SIG_DFL);
    raise(sig);
}

static void install_zpaq_crash_handler() {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = zpaq_crash_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGABRT, &sa, NULL);
    sigaction(SIGBUS,  &sa, NULL);
    sigaction(SIGFPE,  &sa, NULL);
    sigaction(SIGILL,  &sa, NULL);
}

/* ============================================================
 * ZPAQ 压缩 JNI
 *
 * Java_com_pigpress_core_media_NativeLib_zpaqCompress(
 *     String inputPath, String outputPath,
 *     int level, ProgressCallback callback)
 *
 * 返回: 0=成功, 负数=错误
 * ============================================================ */
extern "C" JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_zpaqCompress(
        JNIEnv* env, jclass cls,
        jstring inputPath, jstring outputPath,
        jint level, jobject callback) {

    install_zpaq_crash_handler();
    g_zpaq_cancel = 0;  /* 新任务: 重置取消标志 */

    /* 输入校验 */
    if (level < 0 || level > 9) {
        LOGE("无效压缩级别: %d", level);
        return -10;
    }

    const char* in_path = env->GetStringUTFChars(inputPath, nullptr);
    const char* out_path = env->GetStringUTFChars(outputPath, nullptr);
    if (!in_path || !out_path) {
        return -13;
    }

    /* 映射 level → method string */
    /* 0=store, 1-5 直接用, 6-9 映射到 5 (最高) */
    int zpaq_level = level;
    if (zpaq_level > 5) zpaq_level = 5;
    char method[4];
    snprintf(method, sizeof(method), "%d", zpaq_level);

    /* 信号恢复点 */
    int sig = sigsetjmp(g_zpaq_jmp, 1);
    if (sig != 0) {
        g_zpaq_active = 0;
        LOGE("ZPAQ 压缩因信号 %d 中止", sig);
        env->ReleaseStringUTFChars(inputPath, in_path);
        env->ReleaseStringUTFChars(outputPath, out_path);
        return -99;
    }
    g_zpaq_active = 1;

    /* 打开输入文件 */
    FILE* fin = fopen(in_path, "rb");
    if (!fin) {
        LOGE("无法打开输入: %s", in_path);
        env->ReleaseStringUTFChars(inputPath, in_path);
        env->ReleaseStringUTFChars(outputPath, out_path);
        g_zpaq_active = 0;
        return -1;
    }

    /* 获取文件大小 */
    fseek(fin, 0, SEEK_END);
    long file_size = ftell(fin);
    fseek(fin, 0, SEEK_SET);

    if (file_size <= 0) {
        LOGE("输入文件为空");
        fclose(fin);
        env->ReleaseStringUTFChars(inputPath, in_path);
        env->ReleaseStringUTFChars(outputPath, out_path);
        g_zpaq_active = 0;
        return -2;
    }

    /* 打开输出文件 */
    FILE* fout = fopen(out_path, "wb");
    if (!fout) {
        LOGE("无法创建输出: %s", out_path);
        fclose(fin);
        env->ReleaseStringUTFChars(inputPath, in_path);
        env->ReleaseStringUTFChars(outputPath, out_path);
        g_zpaq_active = 0;
        return -3;
    }

    LOGI("ZPAQ 压缩: %s → %s | 大小=%ld | method=%s%s",
         in_path, out_path, file_size, method,
         level > 5 ? " (级别6-9统一映射到5)" : "");

    /* 创建 Reader/Writer */
    long long t_start = now_ms();
    FileReader reader(fin, file_size, env, callback, "压缩");
    FileWriter writer(fout);

    /* 执行压缩 */
    int ret = 0;
    try {
        libzpaq::compress(&reader, &writer, method);
        fflush(fout);
        long out_size = ftell(fout);
        double sec = (now_ms() - t_start) / 1000.0;
        double avg = sec > 0 ? file_size / 1048576.0 / sec : 0;
        LOGI("ZPAQ 压缩完成: %ld → %ld 字节 (%.1f%%) | 耗时 %.1fs | 平均 %.2f MB/s",
             file_size, out_size,
             file_size > 0 ? 100.0 * out_size / file_size : 0.0,
             sec, avg);
    } catch (const std::exception& e) {
        if (g_zpaq_cancel || strcmp(e.what(), "__CANCELLED__") == 0) {
            LOGI("ZPAQ 压缩被用户取消");
            ret = -100;
        } else {
            LOGE("ZPAQ 压缩异常: %s", e.what());
            ret = -5;
        }
    } catch (...) {
        if (g_zpaq_cancel) { LOGI("ZPAQ 压缩被用户取消"); ret = -100; }
        else { LOGE("ZPAQ 压缩未知异常"); ret = -6; }
    }

    /* 取消时删除半成品输出，防止用户误用不完整压缩包 */
    if (ret == -100) remove(out_path);

    fclose(fin);
    fclose(fout);
    env->ReleaseStringUTFChars(inputPath, in_path);
    env->ReleaseStringUTFChars(outputPath, out_path);
    g_zpaq_active = 0;
    return ret;
}

/* ============================================================
 * ZPAQ 解压 JNI
 *
 * Java_com_pigpress_core_media_NativeLib_zpaqDecompress(
 *     String inputPath, String outputPath,
 *     ProgressCallback callback)
 *
 * 返回: 0=成功, 负数=错误
 * ============================================================ */
extern "C" JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_zpaqDecompress(
        JNIEnv* env, jclass cls,
        jstring inputPath, jstring outputPath,
        jobject callback) {

    install_zpaq_crash_handler();
    g_zpaq_cancel = 0;  /* 新任务: 重置取消标志 */

    const char* in_path = env->GetStringUTFChars(inputPath, nullptr);
    const char* out_path = env->GetStringUTFChars(outputPath, nullptr);
    if (!in_path || !out_path) {
        return -13;
    }

    /* 信号恢复点 */
    int sig = sigsetjmp(g_zpaq_jmp, 1);
    if (sig != 0) {
        g_zpaq_active = 0;
        LOGE("ZPAQ 解压因信号 %d 中止", sig);
        env->ReleaseStringUTFChars(inputPath, in_path);
        env->ReleaseStringUTFChars(outputPath, out_path);
        return -99;
    }
    g_zpaq_active = 1;

    /* 打开输入文件 */
    FILE* fin = fopen(in_path, "rb");
    if (!fin) {
        LOGE("无法打开输入: %s", in_path);
        env->ReleaseStringUTFChars(inputPath, in_path);
        env->ReleaseStringUTFChars(outputPath, out_path);
        g_zpaq_active = 0;
        return -1;
    }

    fseek(fin, 0, SEEK_END);
    long file_size = ftell(fin);
    fseek(fin, 0, SEEK_SET);

    if (file_size <= 0) {
        LOGE("输入文件为空");
        fclose(fin);
        env->ReleaseStringUTFChars(inputPath, in_path);
        env->ReleaseStringUTFChars(outputPath, out_path);
        g_zpaq_active = 0;
        return -2;
    }

    /* 打开输出文件 */
    FILE* fout = fopen(out_path, "wb");
    if (!fout) {
        LOGE("无法创建输出: %s", out_path);
        fclose(fin);
        env->ReleaseStringUTFChars(inputPath, in_path);
        env->ReleaseStringUTFChars(outputPath, out_path);
        g_zpaq_active = 0;
        return -3;
    }

    LOGI("ZPAQ 解压: %s → %s | 大小=%ld", in_path, out_path, file_size);

    /* 创建 Reader/Writer — 解压进度按输入(压缩包)大小计 */
    long long t_start = now_ms();
    FileReader reader(fin, file_size, env, callback, "解压");
    FileWriter writer(fout);

    int ret = 0;
    try {
        libzpaq::decompress(&reader, &writer);
        fflush(fout);
        long out_size = ftell(fout);
        double sec = (now_ms() - t_start) / 1000.0;
        double avg = sec > 0 ? out_size / 1048576.0 / sec : 0;
        LOGI("ZPAQ 解压完成: %ld → %ld 字节 | 耗时 %.1fs | 平均 %.2f MB/s (输出)",
             file_size, out_size, sec, avg);
    } catch (const std::exception& e) {
        if (g_zpaq_cancel || strcmp(e.what(), "__CANCELLED__") == 0) {
            LOGI("ZPAQ 解压被用户取消");
            ret = -100;
        } else {
            LOGE("ZPAQ 解压异常: %s", e.what());
            ret = -5;
        }
    } catch (...) {
        if (g_zpaq_cancel) { LOGI("ZPAQ 解压被用户取消"); ret = -100; }
        else { LOGE("ZPAQ 解压未知异常"); ret = -6; }
    }

    /* 取消时删除半成品输出 */
    if (ret == -100) remove(out_path);

    fclose(fin);
    fclose(fout);
    env->ReleaseStringUTFChars(inputPath, in_path);
    env->ReleaseStringUTFChars(outputPath, out_path);
    g_zpaq_active = 0;
    return ret;
}

/* 设置 ZPAQ 取消标志 — 用户点击"停止"时调用 */
extern "C" JNIEXPORT void JNICALL
Java_com_pigpress_core_media_NativeLib_zpaqCancel(JNIEnv* env, jclass cls) {
    g_zpaq_cancel = 1;
    LOGI("收到取消请求 (ZPAQ)");
}

/* ============================================================
 * ZPAQ 版本信息
 * ============================================================ */
extern "C" JNIEXPORT jstring JNICALL
Java_com_pigpress_core_media_NativeLib_zpaqVersion(JNIEnv* env, jclass cls) {
    return env->NewStringUTF("libzpaq 7.12 (NOJIT interpreter mode)");
}
