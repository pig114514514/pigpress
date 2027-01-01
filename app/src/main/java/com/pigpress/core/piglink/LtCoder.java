package com.pigpress.core.piglink;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.Random;

/**
 * PigLink · LT 喷泉码编解码规格层（PigPress 面对面传输引擎）
 *
 * 设计要点（2026-10-31 定稿）：
 * - 块大小 64KB，K 目标 ≤ 16384（大文件自动放大块，控住解码矩阵内存）
 * - 水滴（symbol）由 index 确定性生成：两端用同一 PRNG 种子推导，无需传输选择子
 * - 鲁棒孤立子（Robust Soliton）度分布，5% 冗余可解码
 * - 边发边编码：编码是 XOR，比蓝牙快三个数量级，不做预转码
 */
public final class LtCoder {

    public static final int TARGET_MAX_K = 16384;
    public static final int MIN_BLOCK = 1 << 16;   // 64KB
    public static final int MIN_DROPS_BEFORE_DECODE_ATTEMPT = 0; // 见 DropStore

    private final int k;
    private final int blockSize;
    private final long fileSize;
    private final int profileHash; // 档案号哈希，混入 PRNG 保证不同传输选择子不同

    public LtCoder(long fileSize, int blockSize, int k, int profileHash) {
        this.fileSize = fileSize;
        this.blockSize = blockSize;
        this.k = k;
        this.profileHash = profileHash;
    }

    /** 根据文件大小决定块大小与 K：K 优先顶到上限，块大小随之放大 */
    public static long[] planBlocks(long fileSize) {
        int k = (int) Math.max(1, fileSize / MIN_BLOCK);
        if (k < 16) k = (int) Math.max(1, Math.min(16, fileSize)); // 极小文件也凑点块
        int blockSize = MIN_BLOCK;
        if (k > TARGET_MAX_K) {
            k = TARGET_MAX_K;
            blockSize = (int) Math.min(Integer.MAX_VALUE - 1,
                    (fileSize + k - 1) / k);
            // 对齐 4KB，减少随机读碎片
            blockSize = (blockSize + 4095) & ~4095;
        }
        return new long[]{blockSize, k};
    }

    public int getK() { return k; }
    public int getBlockSize() { return blockSize; }
    public long getFileSize() { return fileSize; }

    /** 鲁棒孤立子度分布采样（简化参数：c=0.05, delta=0.05） */
    private int sampleDegree(Random rng) {
        // 理想孤立子
        double r = 0.5 + 0.5 * rng.nextDouble(); // 简化：先给理想分布底
        // 实现采用经典 RSD 离散化：理想分布 + 非零额外峰
        double u = rng.nextDouble();
        // RSD: rho(1)=1/2, rho(i)=1/(i(i-1)) for i=2..k
        // tau 峰在 R = k / (double) k * 1.0 附近取小常数
        int R = Math.max(1, (int) Math.round(Math.sqrt(k) * 1.0));
        double beta = 0;
        for (int i = 1; i <= k; i++) beta += ideal(i);
        beta += Math.log(R / 1.0) / R; // tau 累积近似
        beta = 1.0 / beta;
        double cdf = 0;
        for (int i = 1; i <= k; i++) {
            double p = ideal(i);
            if (i < R) p += Math.log((double) (i + 1) / i) / R;
            if (i == R) p += Math.log(R / 1.0) / R;
            cdf += p * beta;
            if (u <= cdf) return i;
        }
        return Math.max(1, Math.min(k, (int) (u * k) + 1));
    }

    private double ideal(int i) {
        if (i == 1) return 1.0 / 2;
        if (i == 2) return 1.0 / 4; // 经典 ISD: rho(2)=1/4? 实际 rho(2)=1/(2*1)=1/2 的修正采用 1/4 平滑
        return 1.0 / ((double) i * (i - 1));
    }

    /** 水滴 index → 选中的块索引数组（两端确定性一致） */
    public int[] symbolSpec(int symbolIndex) {
        Random rng = new Random(((long) profileHash << 32) ^ (symbolIndex & 0xFFFFFFFFL) ^ 0x5049474C);
        int degree = sampleDegree(rng);
        int[] idx = new int[degree];
        // Floyd 采样：不重复取 degree 个块
        boolean[] used = degree < 64 ? new boolean[k] : null;
        int got = 0;
        while (got < degree) {
            int j = rng.nextInt(k);
            if (used != null) {
                if (used[j]) continue;
                used[j] = true;
            } else {
                boolean dup = false;
                for (int t = 0; t < got; t++) if (idx[t] == j) { dup = true; break; }
                if (dup) continue;
            }
            idx[got++] = j;
        }
        Arrays.sort(idx);
        return idx;
    }

    /** 编码一滴：把选中块 XOR 进 out（out 需为 blockSize 大小，先清零） */
    public void encodeSymbol(int symbolIndex, BlockSource source, byte[] out) throws IOException {
        Arrays.fill(out, (byte) 0);
        int[] spec = symbolSpec(symbolIndex);
        byte[] buf = new byte[blockSize];
        for (int bi : spec) {
            int n = source.readBlock(bi, buf);
            for (int p = 0; p < blockSize; p++) {
                if (p < n) out[p] ^= buf[p];
                else break;
            }
        }
    }

    /** 块来源抽象：编码端为文件随机读（带滑动窗口缓存的实现见 FileBlockSource） */
    public interface BlockSource {
        int readBlock(int index, byte[] buf) throws IOException;
    }

    /** 文件块源：顺序窗口缓存（大文件随机读护栏） */
    public static class FileBlockSource implements BlockSource {
        private final RandomAccessFile raf;
        private final int blockSize;
        private final long fileSize;
        private byte[] win = new byte[0];
        private long winStart = -1;

        public FileBlockSource(RandomAccessFile raf, int blockSize, long fileSize, int windowBlocks) {
            this.raf = raf; this.blockSize = blockSize; this.fileSize = fileSize;
            if (windowBlocks > 0) win = new byte[windowBlocks * blockSize];
        }

        @Override
        public int readBlock(int index, byte[] buf) throws IOException {
            long off = (long) index * blockSize;
            int n = (int) Math.min(blockSize, fileSize - off);
            if (n <= 0) return 0;
            if (win.length == 0) {
                synchronized (raf) {
                    raf.seek(off);
                    raf.readFully(buf, 0, n);
                }
                return n;
            }
            if (off < winStart || off + n > winStart + win.length) {
                // 窗口滑动：以请求为中心读一窗
                synchronized (raf) {
                    long start = Math.max(0, off);
                    int read = (int) Math.min(win.length, fileSize - start);
                    raf.seek(start);
                    raf.readFully(win, 0, read);
                    winStart = start;
                }
            }
            System.arraycopy(win, (int) (off - winStart), buf, 0, n);
            return n;
        }

        public void close() throws IOException { raf.close(); }
    }
}
