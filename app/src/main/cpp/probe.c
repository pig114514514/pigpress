// dev278: 六路径变体 × 三层枚举全矩阵探针
// 骇爪情报: MT 用零宽字符绕 FUSE 守护进程的正则匹配(U+200B/U+200C/U+200D)
// 本探针一次测全: 正常/零宽A/零宽B/零宽C/pass_through/data_media × opendir/syscall
#include <jni.h>
#include <stdio.h>
#include <string.h>
#include <dirent.h>
#include <fcntl.h>
#include <unistd.h>
#include <errno.h>
#include <sys/syscall.h>

// musl/bionic 没有公开 linux_dirent64 结构,自己定义
struct dirent64_ {
    unsigned long long d_ino;
    long long d_off;
    unsigned short d_reclen;
    unsigned char d_type;
    char d_name[];
};

// 层3: 直接 syscall openat (绕 libc)
static long raw_openat(const char *path) {
    register long x0 asm("x0") = AT_FDCWD;
    register long x1 asm("x1") = (long)path;
    register long x2 asm("x2") = O_RDONLY | O_DIRECTORY;
    register long x3 asm("x3") = 0;
    asm volatile("svc #0" : "=r"(x0) : "r"(x0), "r"(x1), "r"(x2), "r"(x3), "r"(SYS_openat));
    return x0;
}

static int count_dir(DIR *d) {
    if (!d) return -1;
    int n = 0;
    while (readdir(d)) n++;
    return n;
}

static int count_fd(int fd) {
    if (fd < 0) return -1;
    // getdents64 syscall
    char buf[32768];
    int n = 0;
    while (1) {
        long r = syscall(SYS_getdents64, fd, buf, sizeof(buf));
        if (r <= 0) break;
        for (long off = 0; off < r;) {
            struct dirent64_ *de = (struct dirent64_ *)(buf + off);
            const char *name = de->d_name;
            if (strcmp(name, ".") && strcmp(name, "..")) n++;
            off += de->d_reclen;
        }
    }
    close(fd);
    return n;
}

JNIEXPORT jstring JNICALL
Java_com_pigpress_core_fs_EnumProbe_nativeProbe(JNIEnv *env, jclass cl, jstring jpath) {
    const char *path = (*env)->GetStringUTFChars(env, jpath, 0);
    char out[4096];
    int pos = 0;

    // 层2: libc opendir
    errno = 0;
    DIR *d = opendir(path);
    if (d) {
        int n = count_dir(d);
        closedir(d);
        pos += snprintf(out + pos, sizeof(out) - pos, "opendir成功 %d项 | ", n);
    } else {
        pos += snprintf(out + pos, sizeof(out) - pos, "opendir失败 errno=%d(%s) | ",
                         errno, strerror(errno));
    }

    // 层3: 直接 syscall
    errno = 0;
    long fd = raw_openat(path);
    if (fd >= 0) {
        int n = count_fd((int)fd);
        pos += snprintf(out + pos, sizeof(out) - pos, "syscall成功 %d项", n);
    } else {
        const char *em = (-fd == 13) ? "EACCES" : (-fd == 2) ? "ENOENT" : "其他";
        pos += snprintf(out + pos, sizeof(out) - pos, "syscall失败 err=%ld(%s)", -fd, em);
    }

    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return (*env)->NewStringUTF(env, out);
}
