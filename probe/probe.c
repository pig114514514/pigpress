// dev277: 三层枚举探针——定位 ColorOS Android/data 拦截层
// 层1: Java File.listFiles (Java framework)
// 层2: native opendir/readdir (libc 包装)
// 层3: 直接 syscall 内联汇编 (绕过 libc 的一切插桩)
#include <jni.h>
#include <errno.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <dirent.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/syscall.h>

// arm64 直接 syscall——不经 libc
static long raw_syscall3(long n, long a, long b, long c) {
    register long x8 asm("x8") = n;
    register long x0 asm("x0") = a;
    register long x1 asm("x1") = b;
    register long x2 asm("x2") = c;
    asm volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
    return x0;
}

struct linux_dirent64 { unsigned long long d_ino; long long d_off; unsigned short d_reclen; unsigned char d_type; char d_name[]; };

static int raw_list(const char *path, char *out, int outsz) {
    // SYS_openat=56, SYS_getdents64=61, SYS_close=57 (arm64)
    long fd = raw_syscall3(56, (long)AT_FDCWD, (long)path, O_RDONLY | O_DIRECTORY);
    if (fd < 0) { snprintf(out, outsz, "openat失败 err=%ld", fd); return -1; }
    char buf[32768];
    int total = 0;
    out[0] = 0;
    while (1) {
        long n = raw_syscall3(61, fd, (long)buf, sizeof(buf));
        if (n <= 0) break;
        for (long off = 0; off < n; ) {
            struct linux_dirent64 *d = (struct linux_dirent64 *)(buf + off);
            const char *name = d->d_name;
            if (strcmp(name, ".") && strcmp(name, "..")) {
                if (total < 8) {
                    strncat(out, name, outsz - strlen(out) - 2);
                    strncat(out, "\n", outsz - strlen(out) - 1);
                }
                total++;
            }
            off += d->d_reclen;
        }
    }
    raw_syscall3(57, fd, 0, 0);
    if (total >= 8) { char t[32]; snprintf(t, 32, "…共%d项", total); strncat(out, t, outsz - strlen(out) - 1); }
    else if (total == 0) strncat(out, "(空)", outsz - strlen(out) - 1);
    return total;
}

static int libc_list(const char *path, char *out, int outsz) {
    DIR *d = opendir(path);
    if (!d) { snprintf(out, outsz, "opendir失败 errno=%d", errno); return -1; }
    int total = 0;
    out[0] = 0;
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        if (strcmp(e->d_name, ".") && strcmp(e->d_name, "..")) {
            if (total < 8) { strncat(out, e->d_name, outsz - strlen(out) - 2); strncat(out, "\n", outsz - strlen(out) - 1); }
            total++;
        }
    }
    closedir(d);
    if (total >= 8) { char t[32]; snprintf(t, 32, "…共%d项", total); strncat(out, t, outsz - strlen(out) - 1); }
    else if (total == 0) strncat(out, "(空)", outsz - strlen(out) - 1);
    return total;
}

JNIEXPORT jstring JNICALL
Java_com_pigpress_core_fs_EnumProbe_nativeProbe(JNIEnv *env, jclass cl, jstring jpath) {
    const char *path = (*env)->GetStringUTFChars(env, jpath, 0);
    char a[2048] = "【层2 libc opendir】\n";
    char b[2048] = "【层3 直接syscall】\n";
    char ra[1024] = "", rb[1024] = "";
    libc_list(path, ra, sizeof(ra));
    raw_list(path, rb, sizeof(rb));
    strncat(a, ra, sizeof(a) - strlen(a) - 1);
    strncat(b, rb, sizeof(b) - strlen(b) - 1);
    char *out = malloc(4200);
    snprintf(out, 4200, "%s\n%s", a, b);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    jstring r = (*env)->NewStringUTF(env, out);
    free(out);
    return r;
}
