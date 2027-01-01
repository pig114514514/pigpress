/* 最小 iconv 兼容头 — bionic 无 iconv，供 WavPack CLI 编译 */
#ifndef PIGPRESS_ICONV_STUB_H
#define PIGPRESS_ICONV_STUB_H
#include <stddef.h>
typedef void *iconv_t;
iconv_t iconv_open(const char *tocode, const char *fromcode);
size_t iconv(iconv_t cd, char **inbuf, size_t *inbytesleft,
             char **outbuf, size_t *outbytesleft);
int iconv_close(iconv_t cd);
#endif
