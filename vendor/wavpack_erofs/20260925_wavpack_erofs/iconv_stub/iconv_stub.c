/* iconv 桩 — ①cmake 探测(iconv_open(NULL,NULL))返回成功 ②真实转换一律失败
 * → WavPack CLI 可编译，运行时字符集转换自动降级为"保持原样" */
#include "iconv.h"
iconv_t iconv_open(const char *tocode, const char *fromcode) {
    if (!tocode && !fromcode) return (iconv_t)1;
    return (iconv_t)-1;
}
size_t iconv(iconv_t cd, char **inbuf, size_t *inb, char **outbuf, size_t *outb) {
    (void)cd; (void)inbuf; (void)inb; (void)outbuf; (void)outb;
    return (size_t)-1;
}
int iconv_close(iconv_t cd) { (void)cd; return 0; }
