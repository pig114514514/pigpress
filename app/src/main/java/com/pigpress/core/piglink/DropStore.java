package com.pigpress.core.piglink;

import java.io.*;
import java.util.BitSet;

/**
 * PigLink · 接收端水滴持久化仓
 *
 * 目录布局 files/piglink/<profileId>/：
 *   meta.json   档案（文件名/大小/K/块大小/档案哈希/状态/时间）
 *   have.bin    位图：哪些 index 已落地
 *   pack-NNN    水滴数据，固定 DROPS_PER_PACK 滴/包（定长偏移，随机写友好）
 *
 * 断电重启不丢：每滴落盘即记位图（位图随写随存）。
 */
public final class DropStore implements Closeable {

    public static final int DROPS_PER_PACK = 64;

    private final File dir;
    private final int blockSize;
    private final int k;
    private final BitSet have;
    private final RandomAccessFile[] packs; // 懒打开
    private boolean dirty;

    public DropStore(File dir, int blockSize, int k) throws IOException {
        this.dir = dir;
        this.blockSize = blockSize;
        this.k = k;
        this.have = BitSet.valueOf(loadOrCreate(new File(dir, "have.bin"), (k + 7) / 8));
        this.packs = new RandomAccessFile[(k + DROPS_PER_PACK - 1) / DROPS_PER_PACK];
        if (!dir.exists()) dir.mkdirs();
    }

    private static byte[] loadOrCreate(File f, int len) throws IOException {
        byte[] b = new byte[len];
        if (f.exists()) {
            try (FileInputStream in = new FileInputStream(f)) {
                int got = 0;
                while (got < len) {
                    int r = in.read(b, got, len - got);
                    if (r < 0) break;
                    got += r;
                }
            }
        }
        return b;
    }

    public synchronized boolean has(int idx) { return have.get(idx); }
    public synchronized int count() { return have.cardinality(); }
    public synchronized BitSet haveSet() { return (BitSet) have.clone(); }

    /** 收滴：重复滴直接丢弃（幂等）。 */
    public synchronized void put(int idx, byte[] payload) throws IOException {
        if (idx < 0 || idx >= k) throw new IllegalArgumentException("idx out of range: " + idx);
        if (have.get(idx)) return;
        RandomAccessFile pack = packFor(idx);
        long off = (long) (idx % DROPS_PER_PACK) * blockSize;
        pack.seek(off);
        pack.write(payload, 0, blockSize);
        have.set(idx);
        dirty = true;
    }

    /** 读滴（解码用） */
    public synchronized void get(int idx, byte[] out) throws IOException {
        if (!have.get(idx)) throw new IllegalStateException("drop " + idx + " not present");
        RandomAccessFile pack = packFor(idx);
        long off = (long) (idx % DROPS_PER_PACK) * blockSize;
        pack.seek(off);
        pack.readFully(out, 0, blockSize);
    }

    private RandomAccessFile packFor(int idx) throws IOException {
        int packNo = idx / DROPS_PER_PACK;
        if (packs[packNo] == null) {
            File f = new File(dir, String.format("pack-%04d", packNo));
            packs[packNo] = new RandomAccessFile(f, "rw");
            long want = (long) DROPS_PER_PACK * blockSize;
            if (f.length() < want) packs[packNo].setLength(want);
        }
        return packs[packNo];
    }

    public synchronized void flush() throws IOException {
        if (!dirty || !dir.exists()) return; // 已 wipe 的仓不再回写位图
        try (FileOutputStream out = new FileOutputStream(new File(dir, "have.bin"))) {
            out.write(have.toByteArray());
        }
        dirty = false;
    }

    /** 尾滴补零长度由 fileSize 决定（最后一块可能不满块） */
    public int tailLen(long fileSize) {
        int last = (int) ((fileSize - 1) / blockSize);
        long lastOff = (long) last * blockSize;
        return (int) (fileSize - lastOff);
    }

    public File getDir() { return dir; }

    /** 解码成功/删除时整目录清掉 */
    public static void wipe(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) f.delete();
        dir.delete();
    }

    @Override public void close() throws IOException {
        flush();
        for (RandomAccessFile p : packs) if (p != null) p.close();
    }
}
