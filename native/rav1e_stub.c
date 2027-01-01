/* librav1e.so 桩文件 — 让 libavif.so 能加载，但 rav1e 编码器实际不可用
 * 所有函数返回 0/NULL，libavif 检测到 rav1e 不可用后自动用 libaom
 */

/* 返回类型必须匹配 — 指针函数返回 NULL, 整数函数返回 0 */

/* 版本信息 — 返回 NULL，让 libavif 跳过 rav1e */
const char *rav1e_version_full(void) { return 0; }
const char *rav1e_version_short(void) { return 0; }

/* 配置 */
void *rav1e_config_default(void) { return 0; }
int rav1e_config_set_pixel_format(void *cfg, int a, int b, int c, int d) { return -1; }
int rav1e_config_parse(void *cfg, const char *a, const char *b) { return -1; }
int rav1e_config_parse_int(void *cfg, const char *a, int b) { return -1; }
int rav1e_config_set_color_description(void *cfg, int a, int b, int c, int d) { return -1; }
void rav1e_config_set_content_light(void *cfg, int a, int b) {}
void rav1e_config_set_mastering_display(void *cfg, const void *a) {}
void rav1e_config_unref(void *cfg) {}

/* 上下文 */
void *rav1e_context_new(void *cfg) { return 0; }
void *rav1e_context_new_with_config(void *cfg) { return 0; }
void rav1e_context_free(void *ctx) {}
void rav1e_context_unref(void *ctx) {}
void rav1e_context_request_encoding(void *ctx) {}
const char *rav1e_last_status(void) { return 0; }
const char *rav1e_status_to_str(int s) { return 0; }
void rav1e_set_log_callback(void *a, void *b) {}

/* 两遍编码 */
const void *rav1e_twopass_out(void *ctx) { return 0; }
int rav1e_twopass_in(void *ctx, const void *a, int b) { return -1; }

/* 帧 */
void *rav1e_frame_new(void) { return 0; }
void rav1e_frame_unref(void *frame) {}
int rav1e_frame_fill_plane(void *frame, int a, const void *b, int c, int d) { return -1; }
int rav1e_frame_set_type(void *frame, int a) { return -1; }

/* 编码 */
int rav1e_send_frame(void *ctx, void *frame) { return -1; }
int rav1e_receive_packet(void *ctx, void *pkt) { return -1; }

/* 数据 */
void *rav1e_data_new(void) { return 0; }
void rav1e_data_unref(void *data) {}
void rav1e_data_blob_unref(void *data) {}
void rav1e_packet_unref(void *pkt) {}
void rav1e_encoder_output_unref(void *out) {}
void rav1e_new_unsupported_config(void) {}
