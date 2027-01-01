package com.pigpress.core.engine;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.List;

/**
 * 安全删除 — v1.44.0
 *
 * 口径：NIST SP 800-88 "Clear" 级 —— 单次随机覆写 + fsync + 删除。
 * 依据：
 *  - NIST SP 800-88 Rev.1：单次覆写即可达到 Clear 级；
 *  - Wei et al., USENIX FAST'11：NAND 闪存 FTL 使"原地多轮覆写"失去硬件基础，
 *    Gutmann 35 遍 / DoD 3 遍对现代介质无实效增益（作者本人亦声明过时）；
 *  - Android 10+ 强制 FBE 文件加密，密钥保护本就是主要防线。
 * 诚实定位：降低被普通恢复工具找回的概率，不承诺对抗专业取证。
 * 日志脱敏：调用方不得将本类的被删文件名写入日志（LogSession 约定）。
 */
public final class SecureDelete {

    /** 进度回调：返回 false 表示取消。文件名不外泄——只给序号/字节量。 */
    public interface Progress {
        /** @return false = 请求取消 */
        boolean onProgress(int fileIndex, int fileTotal, long bytesDone, long bytesTotal);
    }

    private SecureDelete() {}

    /**
     * 批量安全删除。文件覆写一遍随机数据后删除；目录递归处理。
     *
     * @return 实际成功删除的文件数（不含目录）
     * @throws IOException 覆写失败（磁盘满/权限）时抛出，调用方决定是否继续
     */
    public static int deleteAll(List<File> targets, Progress cb) throws IOException {
        int total = countFiles(targets);
        int[] idx = {0};
        int[] deleted = {0};
        for (File f : targets) {
            deleteRec(f, idx, total, deleted, cb);
        }
        return deleted[0];
    }

    private static void deleteRec(File f, int[] idx, int total, int[] deleted, Progress cb) throws IOException {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k, idx, total, deleted, cb);
            f.delete(); // rmdir（此时应为空；删不掉就留给系统）
            return;
        }
        idx[0]++;
        long len = f.length();
        wipe(f, idx[0], total, len, cb);
        if (f.delete()) deleted[0]++;
    }

    /** 单文件覆写：1MB 缓冲随机流写满 + fsync。每 5% 报一次进度。 */
    private static void wipe(File f, int idx, int total, long len, Progress cb) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            byte[] buf = new byte[1 << 20];
            java.util.Random rnd = new java.util.Random();
            long left = len, done = 0;
            int lastPct = -1;
            while (left > 0) {
                int n = (int) Math.min(buf.length, left);
                rnd.nextBytes(buf);
                raf.write(buf, 0, n);
                left -= n; done += n;
                if (cb != null) {
                    int pct = len > 0 ? (int) (done * 100 / len) : 100;
                    if (pct >= lastPct + 5 || left == 0) {
                        lastPct = pct;
                        if (!cb.onProgress(idx, total, done, len)) {
                            throw new java.io.InterruptedIOException("已取消");
                        }
                    }
                }
            }
            raf.getFD().sync();
        }
    }

    private static int countFiles(List<File> targets) {
        int n = 0;
        for (File f : targets) n += countRec(f);
        return n;
    }

    private static int countRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            int n = 0;
            if (kids != null) for (File k : kids) n += countRec(k);
            return n;
        }
        return 1;
    }
}
