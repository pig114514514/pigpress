#define _GNU_SOURCE
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <stdint.h>
#include <sched.h>
#include <unistd.h>
#include <setjmp.h>
#include <signal.h>

#define TAG "PigPressJNI"
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* ============================================================
 * SIGSEGV / SIGABRT 信号捕获
 * 如果 native 代码段错误，跳回 JNI 返回错误码而非杀进程
 * ============================================================ */

static sigjmp_buf g_jump_buf;
static volatile sig_atomic_t g_jump_active = 0;
/* 用户取消标志 — opus 编码循环轮询 */
static volatile sig_atomic_t g_cancel = 0;

static void crash_handler(int sig) {
    if (g_jump_active) {
        LOGE("捕获信号 %d, 正在恢复...", sig);
        siglongjmp(g_jump_buf, sig);
    }
    /* 不在可恢复上下文中，恢复默认处理 */
    signal(sig, SIG_DFL);
    raise(sig);
}

static void install_crash_handler() {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = crash_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGABRT, &sa, NULL);
    sigaction(SIGBUS,  &sa, NULL);
    sigaction(SIGFPE,  &sa, NULL);
    sigaction(SIGILL,  &sa, NULL);
}

/* ============================================================
 * CPU 核心控制 JNI
 * ============================================================ */

JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_getCpuCoreCount(JNIEnv *env, jclass cls) {
    return (jint)sysconf(_SC_NPROCESSORS_ONLN);
}

JNIEXPORT jboolean JNICALL
Java_com_pigpress_core_media_NativeLib_setCpuAffinity(JNIEnv *env, jclass cls, jint coreMask) {
    cpu_set_t mask;
    CPU_ZERO(&mask);
    int count = sysconf(_SC_NPROCESSORS_ONLN);
    for (int i = 0; i < count && i < 32; i++) {
        if (coreMask & (1 << i)) {
            CPU_SET(i, &mask);
        }
    }
    int ret = sched_setaffinity(0, sizeof(mask), &mask);
    return (ret == 0) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_getCurrentCpu(JNIEnv *env, jclass cls) {
    return (jint)sched_getcpu();
}

/* 设置取消标志 — 用户点击"停止"时由 Java 层调用 */
JNIEXPORT void JNICALL
Java_com_pigpress_core_media_NativeLib_pigpressCancel(JNIEnv *env, jclass cls) {
    g_cancel = 1;
    LOGI("收到取消请求 (pigpress_jni)");
}

/* ============================================================
 * Opus 编码 JNI — 调用 libopus.so
 * ============================================================ */

#include "opus.h"

static uint32_t ogg_crc_lookup[256];
static int ogg_crc_init = 0;

static void init_ogg_crc() {
    if (ogg_crc_init) return;
    for (int i = 0; i < 256; i++) {
        uint32_t r = i << 24;
        for (int j = 0; j < 8; j++) {
            if (r & 0x80000000)
                r = (r << 1) ^ 0x04c11db7;
            else
                r <<= 1;
        }
        ogg_crc_lookup[i] = r;
    }
    ogg_crc_init = 1;
}

static uint32_t ogg_crc_update(uint32_t crc, const uint8_t *data, int len) {
    for (int i = 0; i < len; i++)
        crc = (crc << 8) ^ ogg_crc_lookup[((crc >> 24) & 0xFF) ^ data[i]];
    return crc;
}

static void write_ogg_page(FILE *f, int header_type, int64_t granule,
                           int serial, int *page_seq,
                           const uint8_t *data, int data_len) {
    init_ogg_crc(); /* ⚠ 必须先建表 — 之前漏了这行，CRC 全错，Mp3Tag 判无效文件 */
    if (data_len > 255 * 255) data_len = 255 * 255;

    int num_segments = 0;
    uint8_t seg_table[255];
    int remaining = data_len;
    while (remaining > 0 && num_segments < 255) {
        int seg_size = remaining > 255 ? 255 : remaining;
        seg_table[num_segments++] = (uint8_t)seg_size;
        remaining -= seg_size;
    }

    uint8_t header[27 + 255];
    memcpy(header, "OggS", 4);
    header[4] = 0;
    header[5] = (uint8_t)header_type;
    header[6] = (uint8_t)(granule);
    header[7] = (uint8_t)(granule >> 8);
    header[8] = (uint8_t)(granule >> 16);
    header[9] = (uint8_t)(granule >> 24);
    header[10] = (uint8_t)(granule >> 32);
    header[11] = (uint8_t)(granule >> 40);
    header[12] = (uint8_t)(granule >> 48);
    header[13] = (uint8_t)(granule >> 56);
    header[14] = (uint8_t)(serial);
    header[15] = (uint8_t)(serial >> 8);
    header[16] = (uint8_t)(serial >> 16);
    header[17] = (uint8_t)(serial >> 24);
    header[18] = (uint8_t)(*page_seq);
    header[19] = (uint8_t)(*page_seq >> 8);
    header[20] = (uint8_t)(*page_seq >> 16);
    header[21] = (uint8_t)(*page_seq >> 24);
    header[22] = 0;
    header[23] = 0;
    header[24] = 0;
    header[25] = 0;
    header[26] = (uint8_t)num_segments;
    memcpy(header + 27, seg_table, num_segments);

    int header_len = 27 + num_segments;

    uint32_t crc = 0;
    crc = ogg_crc_update(crc, header, header_len);
    crc = ogg_crc_update(crc, data, data_len);
    header[22] = (uint8_t)(crc);
    header[23] = (uint8_t)(crc >> 8);
    header[24] = (uint8_t)(crc >> 16);
    header[25] = (uint8_t)(crc >> 24);

    fwrite(header, 1, header_len, f);
    fwrite(data, 1, data_len, f);
    (*page_seq)++;
}

/* ============================================================
 * Ogg 页攒包器 — 多包一页，修复"一页一包"40% 头开销（2026-10-02）
 * 规范: 每包 lacing 末段必须 <255（包长恰为 255 的倍数时补 0 段）；
 *       页 granule = 页内最后完整包结束时的采样位置。
 * ============================================================ */
#define OGG_ACC_MAX_SEGS 255
#define OGG_ACC_MAX_BODY 65025   /* 255*255 */

typedef struct {
    uint8_t body[OGG_ACC_MAX_BODY];
    int     lens[OGG_ACC_MAX_SEGS];  /* 各包长度 */
    int     count;                   /* 已攒包数 */
    int     acc_len;                 /* body 已用字节 */
    int     segs;                    /* 已占段数（含续段） */
} OggAcc;

static int ogg_packet_segs(int len) {
    if (len <= 0) return 0;
    return len / 255 + ((len % 255) ? 1 : 1); /* 尾段必须 <255，整除也要补 0 段 */
}

static void ogg_acc_init(OggAcc *acc) {
    acc->count = 0; acc->acc_len = 0; acc->segs = 0;
}

/* 落页：写出一个页（多包），granule 为调用方传入的累计采样 */
static void ogg_acc_flush(FILE *f, OggAcc *acc, int header_type, int64_t granule,
                          int serial, int *page_seq) {
    if (acc->count == 0) return;
    init_ogg_crc(); /* ⚠ 必须先建表 — 表未建时 CRC 恒 0（单测抓出） */
    uint8_t seg_table[OGG_ACC_MAX_SEGS];
    int nseg = 0;
    for (int i = 0; i < acc->count; i++) {
        int r = acc->lens[i];
        while (r >= 255) { seg_table[nseg++] = 255; r -= 255; }
        seg_table[nseg++] = (uint8_t)r;
    }

    uint8_t header[27 + OGG_ACC_MAX_SEGS];
    memcpy(header, "OggS", 4);
    header[4] = 0;
    header[5] = (uint8_t)header_type;
    for (int i = 0; i < 8; i++) header[6 + i] = (uint8_t)(granule >> (8 * i));
    header[14] = (uint8_t)(serial); header[15] = (uint8_t)(serial >> 8);
    header[16] = (uint8_t)(serial >> 16); header[17] = (uint8_t)(serial >> 24);
    header[18] = (uint8_t)(*page_seq); header[19] = (uint8_t)(*page_seq >> 8);
    header[20] = (uint8_t)(*page_seq >> 16); header[21] = (uint8_t)(*page_seq >> 24);
    header[22] = 0; header[23] = 0; header[24] = 0; header[25] = 0;
    header[26] = (uint8_t)nseg;
    memcpy(header + 27, seg_table, nseg);
    int header_len = 27 + nseg;

    uint32_t crc = 0;
    crc = ogg_crc_update(crc, header, header_len);
    crc = ogg_crc_update(crc, acc->body, acc->acc_len);
    header[22] = (uint8_t)(crc); header[23] = (uint8_t)(crc >> 8);
    header[24] = (uint8_t)(crc >> 16); header[25] = (uint8_t)(crc >> 24);

    fwrite(header, 1, header_len, f);
    fwrite(acc->body, 1, acc->acc_len, f);
    (*page_seq)++;
    ogg_acc_init(acc);
}

/* 返回 0=已装入缓冲，1=先落页再装入 */
static int ogg_acc_add(FILE *f, OggAcc *acc, const uint8_t *pkt, int len,
                       int serial, int *page_seq, int64_t granule_if_flush) {
    int s = ogg_packet_segs(len);
    if (acc->count > 0 && (acc->segs + s > OGG_ACC_MAX_SEGS ||
                           acc->acc_len + len > OGG_ACC_MAX_BODY)) {
        ogg_acc_flush(f, acc, 0x00, granule_if_flush, serial, page_seq);
        return 1;
    }
    memcpy(acc->body + acc->acc_len, pkt, len);
    acc->lens[acc->count++] = len;
    acc->acc_len += len;
    acc->segs += s;
    return 0;
}

static void build_opus_head(uint8_t *buf, int *out_len, int sample_rate, int channels) {
    memcpy(buf, "OpusHead", 8);
    buf[8] = 1;
    buf[9] = (uint8_t)channels;
    buf[10] = 3840 & 0xFF;
    buf[11] = (3840 >> 8) & 0xFF;
    buf[12] = sample_rate & 0xFF;
    buf[13] = (sample_rate >> 8) & 0xFF;
    buf[14] = (sample_rate >> 16) & 0xFF;
    buf[15] = (sample_rate >> 24) & 0xFF;
    buf[16] = 0; buf[17] = 0;
    buf[18] = 0;
    *out_len = 19;
}

JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_opusEncode(JNIEnv *env, jclass cls,
    jstring inputPath, jstring outputPath,
    jint sampleRate, jint channels, jint bitrate, jint application) {

    install_crash_handler();
    g_cancel = 0;  /* 新任务: 重置取消标志 */

    /* 输入校验 */
    if (sampleRate != 8000 && sampleRate != 12000 && sampleRate != 16000
        && sampleRate != 24000 && sampleRate != 48000) {
        LOGE("不支持的采样率: %d", sampleRate);
        return -10;
    }
    if (channels != 1 && channels != 2) {
        LOGE("不支持的声道数: %d", channels);
        return -11;
    }
    if (bitrate < 6000 || bitrate > 510000) {
        LOGE("不支持的码率: %d", bitrate);
        return -12;
    }

    const char *in_path = (*env)->GetStringUTFChars(env, inputPath, NULL);
    const char *out_path = (*env)->GetStringUTFChars(env, outputPath, NULL);

    if (!in_path || !out_path) {
        return -13;
    }

    /* 设置信号恢复点 */
    int sig = sigsetjmp(g_jump_buf, 1);
    if (sig != 0) {
        g_jump_active = 0;
        LOGE("Opus 编码因信号 %d 中止", sig);
        if (in_path) (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
        if (out_path) (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        return -99;
    }
    g_jump_active = 1;

    init_ogg_crc();

    FILE *fin = fopen(in_path, "rb");
    if (!fin) {
        LOGE("无法打开输入文件: %s", in_path);
        (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -1;
    }

    fseek(fin, 0, SEEK_END);
    long file_size = ftell(fin);
    fseek(fin, 0, SEEK_SET);

    if (file_size <= 0) {
        LOGE("PCM 文件为空");
        fclose(fin);
        (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -2;
    }

    int16_t *pcm = malloc(file_size);
    if (!pcm) {
        fclose(fin);
        (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -2;
    }
    size_t bytes_read = fread(pcm, 1, file_size, fin);
    fclose(fin);

    if ((long)bytes_read != file_size) {
        LOGE("短读: 期望 %ld, 实际 %zu", file_size, bytes_read);
        free(pcm);
        (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -2;
    }
    file_size = (long)bytes_read;

    int error;
    OpusEncoder *encoder = opus_encoder_create(sampleRate, channels, application, &error);
    if (!encoder || error != OPUS_OK) {
        LOGE("opus_encoder_create 失败: %d", error);
        free(pcm);
        (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -3;
    }

    opus_encoder_ctl(encoder, OPUS_SET_BITRATE(bitrate));
    opus_encoder_ctl(encoder, OPUS_SET_BANDWIDTH(OPUS_BANDWIDTH_FULLBAND));

    FILE *fout = fopen(out_path, "wb");
    if (!fout) {
        LOGE("无法创建输出文件: %s", out_path);
        opus_encoder_destroy(encoder);
        free(pcm);
        (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -4;
    }

    int serial = 12345;
    int page_seq = 0;

    uint8_t head_buf[64];
    int head_len;
    build_opus_head(head_buf, &head_len, sampleRate, channels);
    write_ogg_page(fout, 0x02, 0, serial, &page_seq, head_buf, head_len);

    /* RFC 7845: 第二页必须是 OpusTags 评论头（vendor string），缺了 Mp3Tag 等严格工具判无效 */
    {
        const char *vendor = "PigPress libopus";
        uint32_t vlen = (uint32_t)strlen(vendor);
        int tags_len = 8 + 4 + vlen + 4;
        uint8_t *tags = (uint8_t *)malloc(tags_len);
        if (tags) {
            memcpy(tags, "OpusTags", 8);
            tags[8]  = vlen & 0xFF; tags[9]  = (vlen >> 8) & 0xFF;
            tags[10] = (vlen >> 16) & 0xFF; tags[11] = (vlen >> 24) & 0xFF;
            memcpy(tags + 12, vendor, vlen);
            uint32_t ncomments = 0;
            tags[12 + vlen]     = ncomments & 0xFF;
            tags[12 + vlen + 1] = (ncomments >> 8) & 0xFF;
            tags[12 + vlen + 2] = (ncomments >> 16) & 0xFF;
            tags[12 + vlen + 3] = (ncomments >> 24) & 0xFF;
            write_ogg_page(fout, 0x00, 0, serial, &page_seq, tags, tags_len);
            free(tags);
        }
    }

    int frame_size = sampleRate / 50;
    long total_samples = file_size / sizeof(int16_t);
    long num_frames = total_samples / (frame_size * channels);

    uint8_t opus_packet[4000];
    int64_t granule = 0;
    /* Ogg Opus 的 granule 恒为 48kHz 刻度（RFC 7845），采样率不足 48k 时需放大 */
    int granule_rate = 48000 / sampleRate;

    /* 多包一页攒包器：修复一页一包的 40% 头开销 */
    OggAcc acc;
    ogg_acc_init(&acc);
    int64_t acc_granule = 0;   /* 当前攒包缓冲内最后一包的结束采样 */

    LOGI("编码: %ld 帧, frame_size=%d, channels=%d", num_frames, frame_size, channels);

    for (long i = 0; i < num_frames; i++) {
        /* 用户取消 — 立刻中止，上层删除半成品 */
        if (g_cancel) {
            fclose(fout);
            opus_encoder_destroy(encoder);
            free(pcm);
            remove(out_path);
            (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
            (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
            g_jump_active = 0;
            LOGI("Opus 编码被用户取消 (%ld/%ld 帧)", i, num_frames);
            return -100;
        }
        int16_t *pcm_ptr = pcm + (i * frame_size * channels);
        int packet_len = opus_encode(encoder, pcm_ptr, frame_size,
                                      opus_packet, sizeof(opus_packet));
        if (packet_len > 0) {
            granule += (int64_t)frame_size * granule_rate;
            /* 装不下则先落页（granule 用缓冲内最后一包的位置） */
            ogg_acc_add(fout, &acc, opus_packet, packet_len, serial,
                        &page_seq, acc_granule);
            acc_granule = granule;
        }
    }
    /* 末页: EOS 标志 + 最终 granule */
    ogg_acc_flush(fout, &acc, 0x04, acc_granule, serial, &page_seq);

    fclose(fout);
    opus_encoder_destroy(encoder);
    free(pcm);

    (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
    (*env)->ReleaseStringUTFChars(env, outputPath, out_path);

    g_jump_active = 0;
    LOGI("Opus 编码完成: %d frames", (int)num_frames);
    return 0;
}

/* ============================================================
 * AVIF 编码 JNI — 调用 libavif.so
 * ============================================================ */

#include "avif.h"

JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_avifEncode(JNIEnv *env, jclass cls,
    jbyteArray rgbaData, jint width, jint height, jint quality, jint speed,
    jstring outputPath) {

    install_crash_handler();

    /* 输入校验 */
    if (width <= 0 || height <= 0 || width > 16384 || height > 16384) {
        LOGE("无效图像尺寸: %dx%d", width, height);
        return -10;
    }
    if (quality < 1 || quality > 100) {
        LOGE("无效质量: %d", quality);
        return -11;
    }
    if (speed < 0 || speed > 10) {
        LOGE("无效速度: %d", speed);
        return -12;
    }

    jsize array_len = (*env)->GetArrayLength(env, rgbaData);
    if (array_len < width * height * 4) {
        LOGE("RGBA 数据不足: 有 %d, 需 %d", array_len, width * height * 4);
        return -13;
    }

    /* 设置信号恢复点 */
    int sig = sigsetjmp(g_jump_buf, 1);
    if (sig != 0) {
        g_jump_active = 0;
        LOGE("AVIF 编码因信号 %d 中止", sig);
        return -99;
    }
    g_jump_active = 1;

    jbyte *rgba = (*env)->GetByteArrayElements(env, rgbaData, NULL);
    if (!rgba) {
        g_jump_active = 0;
        return -1;
    }

    const char *out_path = (*env)->GetStringUTFChars(env, outputPath, NULL);
    if (!out_path) {
        (*env)->ReleaseByteArrayElements(env, rgbaData, rgba, JNI_ABORT);
        g_jump_active = 0;
        return -13;
    }

    avifImage *image = avifImageCreate(width, height, 8, AVIF_PIXEL_FORMAT_YUV444);
    if (!image) {
        (*env)->ReleaseByteArrayElements(env, rgbaData, rgba, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -2;
    }
    image->yuvRange = AVIF_RANGE_FULL;
    /* v1.47.25: 弃用 IDENTITY —— 部分解码器（含安卓图库）不认 identity nclx，
     * 按 BT.601 映射平面导致通道错乱（绿板变红/粉墙）。改用标准 BT.601 真转换，
     * avifImageRGBToYUV 会做正规矩阵变换，全解码器通吃。 */
    image->matrixCoefficients = AVIF_MATRIX_COEFFICIENTS_BT601;

    avifImageAllocatePlanes(image, AVIF_PLANES_YUV);

    avifRGBImage rgb;
    avifRGBImageSetDefaults(&rgb, image);
    rgb.format = AVIF_RGB_FORMAT_RGBA;
    rgb.width = width;
    rgb.height = height;
    rgb.rowBytes = width * 4;
    rgb.pixels = (uint8_t *)rgba;
    rgb.depth = 8;

    avifResult conv_result = avifImageRGBToYUV(image, &rgb);
    if (conv_result != AVIF_RESULT_OK) {
        LOGE("RGB→YUV 失败: %s", avifResultToString(conv_result));
        avifImageDestroy(image);
        (*env)->ReleaseByteArrayElements(env, rgbaData, rgba, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -3;
    }

    avifEncoder *encoder = avifEncoderCreate();
    if (!encoder) {
        avifImageDestroy(image);
        (*env)->ReleaseByteArrayElements(env, rgbaData, rgba, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -4;
    }

    encoder->quality = quality;
    encoder->speed = speed;
    encoder->codecChoice = AVIF_CODEC_CHOICE_AOM;

    avifRWData output = {0};
    avifResult enc_result = avifEncoderWrite(encoder, image, &output);
    if (enc_result != AVIF_RESULT_OK) {
        LOGE("AVIF 编码失败: %s", avifResultToString(enc_result));
        avifRWDataFree(&output);
        avifEncoderDestroy(encoder);
        avifImageDestroy(image);
        (*env)->ReleaseByteArrayElements(env, rgbaData, rgba, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -5;
    }

    /* v1.47.17: 原子写 + 全量校验 —— 修"压坏概率大"：
     * FUSE(/storage) 上 fwrite 短写/写后掉电会产出截断文件；写临时文件，
     * 校验字节数与 fflush/fclose 返回值，全绿才 rename 到目标路径。 */
    char tmp_path[1024];
    snprintf(tmp_path, sizeof(tmp_path), "%s.pigtmp", out_path);
    FILE *f = fopen(tmp_path, "wb");
    if (!f) {
        avifRWDataFree(&output);
        avifEncoderDestroy(encoder);
        avifImageDestroy(image);
        (*env)->ReleaseByteArrayElements(env, rgbaData, rgba, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -6;
    }
    size_t written = 0, total = output.size;
    int io_err = 0;
    while (written < total) {
        size_t n = fwrite(output.data + written, 1, total - written, f);
        if (n == 0) { io_err = 1; break; }
        written += n;
    }
    if (!io_err && fflush(f) != 0) io_err = 1;
    if (!io_err && fclose(f) != 0) io_err = 1;
    if (io_err || written != total) {
        LOGE("AVIF 写盘不完整: %zu/%zu bytes%s", written, total, io_err ? " (io_err)" : "");
        remove(tmp_path);
        avifRWDataFree(&output);
        avifEncoderDestroy(encoder);
        avifImageDestroy(image);
        (*env)->ReleaseByteArrayElements(env, rgbaData, rgba, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -6;
    }
    if (rename(tmp_path, out_path) != 0) {
        remove(tmp_path);
        LOGE("AVIF rename 失败: %s → %s", tmp_path, out_path);
        avifRWDataFree(&output);
        avifEncoderDestroy(encoder);
        avifImageDestroy(image);
        (*env)->ReleaseByteArrayElements(env, rgbaData, rgba, JNI_ABORT);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        g_jump_active = 0;
        return -6;
    }

    LOGI("AVIF 编码完成: %dx%d quality=%d speed=%d size=%zu",
         width, height, quality, speed, output.size);

    avifRWDataFree(&output);
    avifEncoderDestroy(encoder);
    avifImageDestroy(image);
    (*env)->ReleaseByteArrayElements(env, rgbaData, rgba, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, outputPath, out_path);

    g_jump_active = 0;
    return 0;
}

/* ============================================================
 * 获取版本信息
 * ============================================================ */

JNIEXPORT jstring JNICALL
Java_com_pigpress_core_media_NativeLib_getVersions(JNIEnv *env, jclass cls) {
    char buf[512];
    snprintf(buf, sizeof(buf), "opus=%s, avif=%s", opus_get_version_string(), avifVersion());
    return (*env)->NewStringUTF(env, buf);
}

/* ============================================================
 * 外部算法包 (.pigpack) — native 载荷动态加载桥
 * 约定 C ABI: 包内 .so 必须导出
 *   const char* pigpress_algo_name(void);
 *   const char* pigpress_algo_version(void);
 *   int pigpress_algo_compress(const char* in, const char* out, int level);
 *   int pigpress_algo_decompress(const char* in, const char* out);
 * 返回 0=成功; <0=错误
 * ============================================================ */

#include <dlfcn.h>

#define PIG_MAX_ALGOS 16

typedef struct {
    void *handle;
    int (*compress)(const char *, const char *, int);
    int (*decompress)(const char *, const char *);
} pig_algo_t;

static pig_algo_t g_algos[PIG_MAX_ALGOS];
static int g_algo_count = 0;

/* dlopen + dlsym 四符号校验。成功返回槽位 id（>=0），失败返回错误码（<0） */
JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_algoLoad(JNIEnv *env, jclass cls, jstring path) {
    const char *so_path = (*env)->GetStringUTFChars(env, path, NULL);
    if (!so_path) return -1;

    if (g_algo_count >= PIG_MAX_ALGOS) {
        (*env)->ReleaseStringUTFChars(env, path, so_path);
        return -10; /* 槽位满 */
    }

    void *h = dlopen(so_path, RTLD_NOW);
    if (!h) {
        LOGE("algoLoad dlopen 失败: %s", dlerror());
        (*env)->ReleaseStringUTFChars(env, path, so_path);
        return -11; /* dlopen 失败（ABI/依赖/路径问题） */
    }

    void *sym_name = dlsym(h, "pigpress_algo_name");
    void *sym_ver = dlsym(h, "pigpress_algo_version");
    void *sym_c = dlsym(h, "pigpress_algo_compress");
    void *sym_d = dlsym(h, "pigpress_algo_decompress");
    if (!sym_name || !sym_ver || !sym_c || !sym_d) {
        LOGE("algoLoad 符号缺失: name=%p ver=%p compress=%p decompress=%p", sym_name, sym_ver, sym_c, sym_d);
        dlclose(h);
        (*env)->ReleaseStringUTFChars(env, path, so_path);
        return -12; /* 约定接口不完整 */
    }

    int slot = g_algo_count++;
    g_algos[slot].handle = h;
    g_algos[slot].compress = (int (*)(const char *, const char *, int)) sym_c;
    g_algos[slot].decompress = (int (*)(const char *, const char *)) sym_d;
    (*env)->ReleaseStringUTFChars(env, path, so_path);
    return slot;
}

JNIEXPORT jstring JNICALL
Java_com_pigpress_core_media_NativeLib_algoName(JNIEnv *env, jclass cls, jint slot) {
    if (slot < 0 || slot >= g_algo_count) return NULL;
    const char *(*name_fn)(void) = dlsym(g_algos[slot].handle, "pigpress_algo_name");
    if (!name_fn) return NULL;
    const char *n = name_fn();
    return n ? (*env)->NewStringUTF(env, n) : NULL;
}

JNIEXPORT jstring JNICALL
Java_com_pigpress_core_media_NativeLib_algoVersion(JNIEnv *env, jclass cls, jint slot) {
    if (slot < 0 || slot >= g_algo_count) return NULL;
    const char *(*ver_fn)(void) = dlsym(g_algos[slot].handle, "pigpress_algo_version");
    if (!ver_fn) return NULL;
    const char *v = ver_fn();
    return v ? (*env)->NewStringUTF(env, v) : NULL;
}

/* 压缩：sigsetjmp 包住 — 外部库段错误不杀进程 */
JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_algoCompress(JNIEnv *env, jclass cls,
        jint slot, jstring inputPath, jstring outputPath, jint level) {
    if (slot < 0 || slot >= g_algo_count) return -1;
    const char *in_path = (*env)->GetStringUTFChars(env, inputPath, NULL);
    const char *out_path = (*env)->GetStringUTFChars(env, outputPath, NULL);
    if (!in_path || !out_path) { return -2; }

    /* 信号恢复环境（沿用 avif 的 g_jump_buf 机制） */
    if (sigsetjmp(g_jump_buf, 1) != 0) {
        LOGE("外部算法压缩 native 崩溃，已恢复");
        (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        return -99;
    }
    g_jump_active = 1;

    int ret = g_algos[slot].compress(in_path, out_path, (int) level);

    g_jump_active = 0;
    (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
    (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
    return ret;
}

JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_algoDecompress(JNIEnv *env, jclass cls,
        jint slot, jstring inputPath, jstring outputPath) {
    if (slot < 0 || slot >= g_algo_count) return -1;
    const char *in_path = (*env)->GetStringUTFChars(env, inputPath, NULL);
    const char *out_path = (*env)->GetStringUTFChars(env, outputPath, NULL);
    if (!in_path || !out_path) { return -2; }

    if (sigsetjmp(g_jump_buf, 1) != 0) {
        LOGE("外部算法解压 native 崩溃，已恢复");
        (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
        (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
        return -99;
    }
    g_jump_active = 1;

    int ret = g_algos[slot].decompress(in_path, out_path);

    g_jump_active = 0;
    (*env)->ReleaseStringUTFChars(env, inputPath, in_path);
    (*env)->ReleaseStringUTFChars(env, outputPath, out_path);
    return ret;
}

JNIEXPORT jint JNICALL
Java_com_pigpress_core_media_NativeLib_algoUnload(JNIEnv *env, jclass cls, jint slot) {
    if (slot < 0 || slot >= g_algo_count) return -1;
    dlclose(g_algos[slot].handle);
    g_algos[slot].handle = NULL;
    /* 槽位不回收（防句柄悬空），App 生命周期内最多 16 个外部库 */
    return 0;
}

/* ============================================================
 * v1.47.43: AVIF 软解 JNI — 系统 BitmapFactory 解不开的 AVIF（10bit/冷门
 * profile）兜底走 libavif+dav1d。实现与 PigChat MediaKit 同源（已真机验证）。
 * 输入: byte[] 图像文件内容
 * 输出: int[] = [w, h, ARGB...]；失败 NULL
 * ============================================================ */
#include <string.h>
#include <stdlib.h>

JNIEXPORT jintArray JNICALL
Java_com_pigpress_core_media_NativeLib_avifDecode(JNIEnv *env, jclass cls,
    jbyteArray jdata)
{
    (void)cls;
    jsize len = (*env)->GetArrayLength(env, jdata);
    if (len <= 0) return NULL;
    jbyte *buf = (*env)->GetByteArrayElements(env, jdata, NULL);
    if (!buf) return NULL;

    jintArray result = NULL;
    uint32_t *pixels = NULL;

    avifDecoder *dec = avifDecoderCreate();
    if (!dec) { (*env)->ReleaseByteArrayElements(env, jdata, buf, JNI_ABORT); return NULL; }
    avifDecoderSetIOMemory(dec, (const uint8_t *)buf, (size_t)len);

    avifResult res = avifDecoderParse(dec);
    if (res != AVIF_RESULT_OK) {
        LOGE("avif parse 失败: %s", avifResultToString(res));
        goto avif_done;
    }
    res = avifDecoderNextImage(dec);
    if (res != AVIF_RESULT_OK) {
        LOGE("avif 解帧失败: %s", avifResultToString(res));
        goto avif_done;
    }

    {
        uint32_t w = dec->image->width, h = dec->image->height;
        avifRGBImage rgb;
        avifRGBImageSetDefaults(&rgb, dec->image);
        rgb.format = AVIF_RGB_FORMAT_RGBA;
        rgb.depth = 8;
        avifRGBImageAllocatePixels(&rgb);
        if (avifImageYUVToRGB(dec->image, &rgb) != AVIF_RESULT_OK) {
            LOGE("avif YUV→RGB 失败");
            avifRGBImageFreePixels(&rgb);
            goto avif_done;
        }

        pixels = (uint32_t *)malloc((size_t)w * h * 4);
        if (pixels) {
            const uint8_t *p = rgb.pixels;
            for (uint32_t i = 0; i < (size_t)w * h; i++) {
                uint8_t r = p[i*4], g = p[i*4+1], b = p[i*4+2], a = p[i*4+3];
                pixels[i] = ((uint32_t)a << 24) | (r << 16) | (g << 8) | b;
            }
            result = (*env)->NewIntArray(env, 2 + (jsize)w * h);
            if (result) {
                jint header[2] = { (jint)w, (jint)h };
                (*env)->SetIntArrayRegion(env, result, 0, 2, header);
                (*env)->SetIntArrayRegion(env, result, 2, (jsize)w * h, (jint *)pixels);
            }
            free(pixels);
        }
        avifRGBImageFreePixels(&rgb);
    }

avif_done:
    avifDecoderDestroy(dec);
    (*env)->ReleaseByteArrayElements(env, jdata, buf, JNI_ABORT);
    return result;
}
