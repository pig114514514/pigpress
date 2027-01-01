package com.pigpress.core.media;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 通用 Ogg Opus 重封装修复器（纯 Java，字节级）。
 *
 * 适用：缺 OpusTags 头 / 页 CRC 错误 / granule 比例错误 / 尾部截断 / 页序号混乱
 * 的 .opus/.ogg 文件——不限来源。原理：Opus 音频包自包含，解析出全部包后
 * 按 RFC 7845 规范重新封装（补 OpusTags、重算 CRC、granule 按 48kHz 刻度重建）。
 *
 * 不能救：已丢失的数据（截断尾巴之外的）、非 Opus 的其他 Ogg 流（Theora 等）。
 */
public final class OggRepair {

    public static final class Report {
        public int pagesIn, pagesOut, packets;
        public int crcErrors, resyncs, droppedBytes;
        public boolean hadOpusTags, truncated;
        public long durationMs;     // 重算后的时长
        public String error;

        public String summary() {
            if (error != null) return "❌ " + error;
            return "✅ 修复完成\n"
                + "页: " + pagesIn + " → " + pagesOut
                + (crcErrors > 0 ? "（其中 " + crcErrors + " 页 CRC 错误已重算）" : "")
                + "\n音频包: " + packets + " 个 · 时长 ≈ " + durationMs / 1000 + "s"
                + (hadOpusTags ? "" : "\n补写了缺失的 OpusTags 头")
                + (truncated ? "\n⚠ 源文件尾部截断，末尾不完整数据已丢弃" : "")
                + (resyncs > 0 ? "\n跳过损坏区 " + resyncs + " 处（" + droppedBytes + " 字节）" : "");
        }
    }

    // ── 页解析 ──

    private static final class Page {
        byte headerType;
        long granule;
        int seq;
        final List<byte[]> packets = new ArrayList<>(); // 本页结束的完整包（续包由解析器拼接）
    }

    /** 流式读页 + 跨页拼包。损坏页跳过并重同步。返回 null = 流结束。 */
    private static final class PageReader {
        private final FileInputStream in;
        private long filePos = 0;
        int crcErrors = 0, resyncs = 0;
        long droppedBytes = 0;
        private byte[] pendingPacket = null; // 跨页未完成的包

        PageReader(FileInputStream in) { this.in = in; }

        private int read(byte[] b) throws IOException {
            int n = in.read(b);
            if (n > 0) filePos += n;
            return n;
        }

        /** 读一页并解出完整包。返回 false = EOF 或无法继续。 */
        boolean next(Page out) throws IOException {
            byte[] h = new byte[27];
            while (true) {
                int got = readFully(h);
                if (got == 0) return false; // EOF
                if (got == 27 && h[0] == 'O' && h[1] == 'g' && h[2] == 'g' && h[3] == 'S') break;
                // 损坏 → 逐字节滑动重同步到下一个 OggS
                resyncs++;
                droppedBytes += got;
                byte[] one = new byte[1];
                while (true) {
                    if (read(one) <= 0) return false;
                    droppedBytes++;
                    // 滑窗：把 h 左移一格再补一字节，省事起见只对齐魔数
                    System.arraycopy(h, 1, h, 0, 26);
                    h[26] = one[0];
                    if (h[0] == 'O' && h[1] == 'g' && h[2] == 'g' && h[3] == 'S') break;
                }
                // 重同步后 h 是完整 27 字节头（最后一格对齐），继续
            }
            int nseg = h[26] & 0xFF;
            byte[] segTable = new byte[nseg];
            if (readFully(segTable) != nseg) { truncatedTail(); return false; }

            int bodyLen = 0;
            for (byte s : segTable) bodyLen += s & 0xFF;
            byte[] body = new byte[bodyLen];
            if (readFully(body) != bodyLen) { truncatedTail(); return false; }

            // CRC 校验
            long stored = (h[22] & 0xFFL) | (h[23] & 0xFFL) << 8 | (h[24] & 0xFFL) << 16 | (h[25] & 0xFFL) << 24;
            h[22] = h[23] = h[24] = h[25] = 0;
            if (oggCrc(h, segTable, body) != stored) crcErrors++;

            out.headerType = h[5];
            out.granule = 0;
            for (int i = 0; i < 8; i++) out.granule |= (h[6 + i] & 0xFFL) << (8 * i);
            out.seq = 0;
            for (int i = 0; i < 4; i++) out.seq |= (h[18 + i] & 0xFF) << (8 * i);
            out.packets.clear();

            // 按 lacing 切包（跨页续包拼接）
            int off = 0;
            List<Integer> segLens = new ArrayList<>();
            for (byte s : segTable) segLens.add(s & 0xFF);
            int i = 0;
            while (i < nseg) {
                java.io.ByteArrayOutputStream pkt = pendingPacket == null
                        ? new java.io.ByteArrayOutputStream() : new java.io.ByteArrayOutputStream();
                if (pendingPacket != null) { pkt.write(pendingPacket, 0, pendingPacket.length); pendingPacket = null; }
                boolean done = false;
                while (i < nseg) {
                    int l = segLens.get(i++);
                    pkt.write(body, off, l);
                    off += l;
                    if (l < 255) { done = true; break; } // <255 的段 = 包尾
                }
                if (done) {
                    byte[] p = pkt.toByteArray();
                    if (p.length > 0) out.packets.add(p);
                } else {
                    // 包跨到下一页
                    pendingPacket = pkt.toByteArray();
                }
            }
            return true;
        }

        private void truncatedTail() { /* 由调用方通过 EOF 返回感知 */ }

        private int readFully(byte[] b) throws IOException {
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
            return off;
        }
    }

    // ── Ogg CRC（多项式 0x04c11db7，不反射，初值 0）──

    private static final int[] CRC_TABLE = new int[256];
    static {
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int j = 0; j < 8; j++) r = (r & 0x80000000) != 0 ? (r << 1) ^ 0x04c11db7 : r << 1;
            CRC_TABLE[i] = r;
        }
    }

    private static long oggCrc(byte[] header, byte[] segTable, byte[] body) {
        int crc = 0;
        crc = crcUpdate(crc, header, 0, header.length);
        crc = crcUpdate(crc, segTable, 0, segTable.length);
        crc = crcUpdate(crc, body, 0, body.length);
        return crc & 0xFFFFFFFFL;
    }

    private static int crcUpdate(int crc, byte[] b, int off, int len) {
        for (int i = off; i < off + len; i++)
            crc = ((crc << 8) & ~0xFF) ^ CRC_TABLE[((crc >>> 24) & 0xFF) ^ (b[i] & 0xFF)];
        return crc;
    }

    // ── 页写出 ──

    private static void writePage(FileOutputStream out, int headerType, long granule,
                                  int serial, int[] seq, List<byte[]> packets) throws IOException {
        // lacing 值序列
        List<Integer> lacing = new ArrayList<>();
        List<byte[]> payload = new ArrayList<>();
        long total = 0;
        for (byte[] p : packets) {
            payload.add(p);
            int n = p.length;
            total += n;
            while (n >= 255) { lacing.add(255); n -= 255; }
            lacing.add(n);
        }
        if (total > 65025) throw new IOException("页载荷超限"); // 255*255

        byte[] h = new byte[27 + lacing.size()];
        h[0] = 'O'; h[1] = 'g'; h[2] = 'g'; h[3] = 'S';
        h[4] = 0;
        h[5] = (byte) headerType;
        for (int i = 0; i < 8; i++) h[6 + i] = (byte) (granule >> (8 * i));
        h[14] = (byte) serial; h[15] = (byte) (serial >> 8);
        h[16] = (byte) (serial >> 16); h[17] = (byte) (serial >> 24);
        h[18] = (byte) seq[0]; h[19] = (byte) (seq[0] >> 8);
        h[20] = (byte) (seq[0] >> 16); h[21] = (byte) (seq[0] >> 24);
        h[26] = (byte) lacing.size(); // ⚠ 段数——漏了这行整个段表错位一字节
        for (int i = 0; i < lacing.size(); i++) h[27 + i] = (byte) (int) lacing.get(i);

        int crc = 0;
        crc = crcUpdate(crc, h, 0, h.length);
        for (byte[] p : payload) crc = crcUpdate(crc, p, 0, p.length);
        h[22] = (byte) crc; h[23] = (byte) (crc >> 8);
        h[24] = (byte) (crc >> 16); h[25] = (byte) (crc >> 24);

        out.write(h);
        for (byte[] p : payload) out.write(p);
        seq[0]++;
    }

    /** 主入口：修复 inPath → outPath */
    public static Report repair(String inPath, String outPath) {
        Report r = new Report();
        try (FileInputStream in = new FileInputStream(inPath)) {
            PageReader reader = new PageReader(in);
            byte[] opusHead = null, opusTags = null;
            List<byte[]> audio = new ArrayList<>();
            int serial = 0x50494753; // "PIGS"

            Page page = new Page();
            boolean seenFirst = false;
            while (reader.next(page)) {
                r.pagesIn++;
                for (byte[] p : page.packets) {
                    if (!seenFirst) {
                        if (p.length >= 19 && p[0] == 'O' && p[1] == 'p' && p[2] == 'u' && p[3] == 's'
                                && p[4] == 'H' && p[5] == 'e' && p[6] == 'a' && p[7] == 'd') {
                            opusHead = p;
                            seenFirst = true;
                            continue;
                        }
                        // 第一页不是 OpusHead → 不是 Opus 流
                        r.error = "不是 Ogg Opus 流（首包无 OpusHead）";
                        return r;
                    }
                    if (opusTags == null && p.length >= 8 && p[0] == 'O' && p[1] == 'p' && p[2] == 'u'
                            && p[3] == 's' && p[4] == 'T' && p[5] == 'a' && p[6] == 'g' && p[7] == 's') {
                        opusTags = p;
                        continue;
                    }
                    audio.add(p);
                }
            }
            r.truncated = reader.resyncs > 0 || (r.pagesIn > 0 && audio.isEmpty());
            if (opusHead == null) { r.error = "未找到 OpusHead（文件可能完全损坏）"; return r; }
            r.hadOpusTags = opusTags != null;
            r.crcErrors = reader.crcErrors;
            r.resyncs = reader.resyncs;
            r.droppedBytes = (int) reader.droppedBytes;

            // 时长：按 TOC 逐包累加（48kHz 刻度）
            long samples48k = 0;
            for (byte[] p : audio) samples48k += tocSamples(p);
            r.durationMs = samples48k / 48;
            r.packets = audio.size();

            // 重新封装：Head → Tags(缺则补) → 音频页（每页 ≤255 段、≤64KB）
            try (FileOutputStream out = new FileOutputStream(outPath)) {
                int[] seq = {0};
                writePage(out, 0x02, 0, serial, seq, listOf(opusHead));
                r.pagesOut++;
                List<byte[]> tagsPage = listOf(opusTags != null ? opusTags : defaultTags());
                writePage(out, 0x00, 0, serial, seq, tagsPage);
                r.pagesOut++;
                long granule = 0;
                List<byte[]> acc = new ArrayList<>();
                int accLen = 0;
                for (int i = 0; i < audio.size(); i++) {
                    byte[] p = audio.get(i);
                    acc.add(p); accLen += p.length;
                    granule += tocSamples(p);
                    boolean last = i == audio.size() - 1;
                    if (accLen > 60000 || acc.size() >= 255 || last) {
                        writePage(out, last ? 0x04 : 0x00, granule, serial, seq, acc);
                        r.pagesOut++;
                        acc = new ArrayList<>();
                        accLen = 0;
                    }
                }
            }
            return r;
        } catch (Exception e) {
            r.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            return r;
        }
    }

    private static List<byte[]> listOf(byte[] b) {
        List<byte[]> l = new ArrayList<>();
        l.add(b);
        return l;
    }

    private static byte[] defaultTags() {
        String vendor = "PigPress OggRepair";
        byte[] v = vendor.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] t = new byte[8 + 4 + v.length + 4];
        System.arraycopy("OpusTags".getBytes(), 0, t, 0, 8);
        t[8] = (byte) v.length; t[9] = (byte) (v.length >> 8);
        t[10] = (byte) (v.length >> 16); t[11] = (byte) (v.length >> 24);
        System.arraycopy(v, 0, t, 12, v.length);
        return t;
    }

    /**
     * Opus TOC 解析 → 本包占用的 48kHz 采样数。
     * 配置号→帧长按 RFC 6716 §3.1 分三段（2026-10-02 修复：原实现全用 SILK 表，
     * Hybrid/CELT 全错——config 15 被算成 60ms 导致时长 ×3）：
     *   0-11  SILK:  (config&3) → 10/20/40/60 ms
     *   12-13 Hybrid: 10 ms；14-15 Hybrid: 20 ms
     *   16-31 CELT: (config-16)/4 → 2.5/5/10/20 ms
     * 每包帧数：code 0=1帧, 1/2=2帧, 3=帧数字节（低6位+1）。
     */
    static long tocSamples(byte[] p) {
        if (p.length == 0) return 0;
        int toc = p[0] & 0xFF;
        int config = toc >> 3;
        int code = toc & 0x03;
        int frames;
        if (code == 0) frames = 1;
        else if (code == 1 || code == 2) frames = 2;
        else {
            if (p.length < 2) return 0;
            frames = (p[1] & 0x3F) + 1; // code 3: 第二字节低 6 位 = 帧数-1
        }
        long samplesPerFrame;
        if (config < 12) {
            samplesPerFrame = new long[]{480, 960, 1920, 2880}[config & 3]; // 10/20/40/60ms
        } else if (config < 14) {
            samplesPerFrame = 480;  // Hybrid 10ms
        } else if (config < 16) {
            samplesPerFrame = 960;  // Hybrid 20ms
        } else {
            samplesPerFrame = new long[]{120, 240, 480, 960}[(config - 16) / 4]; // CELT 2.5/5/10/20ms
        }
        return samplesPerFrame * frames;
    }
}
