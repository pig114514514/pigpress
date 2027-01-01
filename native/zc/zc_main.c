/* zc — libarchive .Z (LZW compress) 单文件压缩/解压 CLI
 * 用法: zc c <input>      压缩 → stdout (.Z)
 *       zc d <input>      解压 → stdout
 * 静态链接 libarchive（ARM64, 仅 compress filter + raw）
 */
#include <archive.h>
#include <archive_entry.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>

#define BUF (64 * 1024)

static int compress_z(const char *in) {
    struct archive *a = archive_write_new();
    struct archive_entry *entry;
    char buf[BUF];
    int fd, r;
    ssize_t n;
    long long total = 0, done = 0;

    archive_write_add_filter_compress(a);   /* LZW .Z, 16-bit */
    archive_write_set_format_raw(a);
    { FILE *fo = stdout; archive_write_open_FILE(a, fo); }

    fd = open(in, O_RDONLY);
    if (fd < 0) { fprintf(stderr, "open %s failed\n", in); return 2; }
    total = lseek(fd, 0, SEEK_END); lseek(fd, 0, SEEK_SET);

    entry = archive_entry_new();
    archive_entry_set_pathname(entry, "data");
    archive_entry_set_size(entry, total);
    archive_entry_set_filetype(entry, AE_IFREG);
    archive_entry_set_perm(entry, 0644);
    r = archive_write_header(a, entry);
    if (r != ARCHIVE_OK) { fprintf(stderr, "%s\n", archive_error_string(a)); return 3; }

    while ((n = read(fd, buf, BUF)) > 0) {
        la_ssize_t w = archive_write_data(a, buf, n);
        if (w < 0) { fprintf(stderr, "%s\n", archive_error_string(a)); return 3; }
        done += n;
        fprintf(stderr, "PROGRESS %lld %lld\n", done, total);
    }
    archive_write_finish_entry(a);
    archive_entry_free(entry);
    archive_write_close(a);
    archive_write_free(a);
    close(fd);
    return 0;
}

static int decompress_z(const char *in) {
    struct archive *a = archive_read_new();
    struct archive_entry *entry;
    const void *blk;
    size_t sz;
    la_int64_t off;
    int r;

    archive_read_support_filter_compress(a);
    archive_read_support_format_raw(a);
    if ((r = archive_read_open_filename(a, in, BUF)) != ARCHIVE_OK) {
        fprintf(stderr, "%s\n", archive_error_string(a));
        return 2;
    }
    if (archive_read_next_header(a, &entry) != ARCHIVE_OK) {
        fprintf(stderr, "%s\n", archive_error_string(a));
        return 3;
    }
    for (;;) {
        r = archive_read_data_block(a, &blk, &sz, &off);
        if (r == ARCHIVE_EOF) break;
        if (r != ARCHIVE_OK) { fprintf(stderr, "%s\n", archive_error_string(a)); return 3; }
        if (sz > 0) fwrite(blk, 1, sz, stdout);
    }
    archive_read_close(a);
    archive_read_free(a);
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 3 || argv[1][1] != '\0') {
        fprintf(stderr, "usage: zc c|d <file>\n");
        return 1;
    }
    if (argv[1][0] == 'c') return compress_z(argv[2]);
    if (argv[1][0] == 'd') return decompress_z(argv[2]);
    fprintf(stderr, "usage: zc c|d <file>\n");
    return 1;
}
