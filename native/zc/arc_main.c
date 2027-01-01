/* arc — libarchive 万能读取 CLI（RAR5/CPIO/AR 等仅解压格式）
 * 用法: arc x <archive> <outdir>   解压全部条目
 *       arc l <archive>            列表: 每行 "size\tname"
 */
#include <archive.h>
#include <archive_entry.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <limits.h>
#include <errno.h>

#define BUF (64 * 1024)

static int safe_path(const char *outdir, const char *name, char *dest, size_t dsz) {
    /* 防路径穿越: 拒绝绝对路径与 .. 成分 */
    if (name[0] == '/' || strstr(name, "../") || strcmp(name, "..") == 0) return -1;
    if (snprintf(dest, dsz, "%s/%s", outdir, name) >= (int)dsz) return -1;
    return 0;
}

static void mkdirs_for(const char *path) {
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') { *p = 0; mkdir(tmp, 0755); *p = '/'; }
    }
}

static int do_extract(const char *arc, const char *outdir) {
    struct archive *a = archive_read_new();
    struct archive_entry *entry;
    char buf[BUF], dest[PATH_MAX];
    int r;
    long long total = 0, done = 0;

    mkdir(outdir, 0755);
    archive_read_support_filter_all(a);
    archive_read_support_format_all(a);
    if ((r = archive_read_open_filename(a, arc, BUF)) != ARCHIVE_OK) {
        fprintf(stderr, "PROGRESS %lld %lld open: %s\n", 0LL, 0LL, archive_error_string(a));
        return 2;
    }
    /* 先统计总大小（尽力而为） */
    {
        struct archive *b = archive_read_new();
        archive_read_support_filter_all(b);
        archive_read_support_format_all(b);
        if (archive_read_open_filename(b, arc, BUF) == ARCHIVE_OK) {
            while (archive_read_next_header(b, &entry) == ARCHIVE_OK)
                total += archive_entry_size(entry);
        }
        archive_read_free(b);
    }
    fprintf(stderr, "PROGRESS 0 %lld\n", total);

    while ((r = archive_read_next_header(a, &entry)) != ARCHIVE_EOF) {
        if (r != ARCHIVE_OK) { fprintf(stderr, "ERR %s\n", archive_error_string(a)); return 3; }
        const char *name = archive_entry_pathname(entry);
        if (safe_path(outdir, name, dest, sizeof(dest)) != 0) {
            fprintf(stderr, "ERR skip unsafe path: %s\n", name);
            archive_read_data_skip(a);
            continue;
        }
        if (archive_entry_filetype(entry) == AE_IFDIR) {
            mkdirs_for(dest); mkdir(dest, 0755);
            continue;
        }
        mkdirs_for(dest);
        FILE *fo = fopen(dest, "wb");
        if (!fo) { fprintf(stderr, "ERR open %s: %s\n", dest, strerror(errno)); return 4; }
        la_ssize_t n;
        while ((n = archive_read_data(a, buf, BUF)) > 0) {
            fwrite(buf, 1, n, fo);
            done += n;
            fprintf(stderr, "PROGRESS %lld %lld\n", done, total);
        }
        fclose(fo);
        if (n < 0) { fprintf(stderr, "ERR %s\n", archive_error_string(a)); return 5; }
    }
    archive_read_close(a);
    archive_read_free(a);
    fprintf(stderr, "PROGRESS %lld %lld\n", total, total);
    return 0;
}

static int do_list(const char *arc) {
    struct archive *a = archive_read_new();
    struct archive_entry *entry;
    int r;
    archive_read_support_filter_all(a);
    archive_read_support_format_all(a);
    if ((r = archive_read_open_filename(a, arc, BUF)) != ARCHIVE_OK) {
        fprintf(stderr, "ERR %s\n", archive_error_string(a));
        return 2;
    }
    while ((r = archive_read_next_header(a, &entry)) != ARCHIVE_EOF) {
        if (r != ARCHIVE_OK) { fprintf(stderr, "ERR %s\n", archive_error_string(a)); return 3; }
        printf("%lld\t%s\n", archive_entry_size(entry), archive_entry_pathname(entry));
    }
    archive_read_close(a);
    archive_read_free(a);
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 3 || argv[1][1] != '\0') { fprintf(stderr, "usage: arc x <archive> <outdir> | arc l <archive>\n"); return 1; }
    if (argv[1][0] == 'x' && argc >= 4) return do_extract(argv[2], argv[3]);
    if (argv[1][0] == 'l') return do_list(argv[2]);
    fprintf(stderr, "usage: arc x <archive> <outdir> | arc l <archive>\n");
    return 1;
}
