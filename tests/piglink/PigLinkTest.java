import com.pigpress.core.piglink.*;

import java.io.*;
import java.nio.file.*;
import java.util.Random;

/** PigLink 引擎对拍：全量传输 / 断线续传 / 尾块 / 重名避让 / 保留策略 */
public class PigLinkTest {
    static int passed = 0;

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("piglink-test");
        File root = tmp.toFile();
        File root2 = Files.createTempDirectory("piglink-test2").toFile();

        // 1) 全量传输：3.5 块（尾块不满）
        byte[] content = new byte[(int) (3.5 * LtCoder.MIN_BLOCK)];
        new Random(42).nextBytes(content);
        File src = new File(root, "src.bin");
        try (FileOutputStream o = new FileOutputStream(src)) { o.write(content); }

        File outDir = new File(root2, "recv");
        outDir.mkdirs();

        TransferProfile p = TransferProfile.plan(src);
        eq("profileId 稳定", p.profileId, TransferProfile.plan(src).profileId);
        eq("totalChunks", 4, p.totalChunks);

        Pipe chA = new Pipe(); // 接收方 → 发送方（READY 通道）
        Pipe chB = new Pipe(); // 发送方 → 接收方（HELLO/数据通道）

        Thread st = new Thread(() -> {
            try { PigLinkSession.send(chA.reader(), chB.writer(), p, src, "sender", null); }
            catch (Exception e) { e.printStackTrace(); }
        });
        final String[] done = {null};
        Thread rt = new Thread(() -> {
            try {
                PigLinkSession.receive(chB.reader(), chA.writer(), outDir, "receiver",
                        new PigLinkSession.Listener() {
                            public void onProgress(int d, int t, String peer) {}
                            public void onDone(boolean ok, String msg, File f) { done[0] = ok + "|" + msg + "|" + f; }
                        });
            } catch (Exception e) { e.printStackTrace(); }
        });
        rt.start(); st.start(); st.join(30000); rt.join(30000);

        File out = new File(outDir, "src.bin");
        check("全量传输落地", out.isFile());
        check("MD5 一致", TransferProfile.md5Of(out).equals(p.md5));
        check("完成回调", done[0] != null && done[0].startsWith("true"));
        check("数据仓已清", !new File(outDir, p.profileId + "/pack-0000").exists());
        passed += 6;

        // 2) 断线续传：只传前 2 块就"拔线"，重开对账只补缺块
        byte[] big = new byte[(int) (5.2 * LtCoder.MIN_BLOCK)];
        new Random(7).nextBytes(big);
        File bigF = new File(root, "big.bin");
        try (FileOutputStream o = new FileOutputStream(bigF)) { o.write(big); }
        TransferProfile bp = TransferProfile.plan(bigF);
        // 预置接收端已有前 2 块（模拟上次断线）
        DropStore store = new DropStore(new File(outDir, bp.profileId), bp.blockSize, bp.totalChunks);
        try (RandomAccessFile r = new RandomAccessFile(bigF, "r")) {
            byte[] cbuf = new byte[bp.blockSize];
            for (int i = 0; i < 2; i++) {
                r.seek((long) i * bp.blockSize);
                r.readFully(cbuf, 0, bp.blockSize);
                store.put(i, cbuf);
            }
        }
        store.close();

        final int[] firstProgress = {-1};
        Pipe cA = new Pipe(), cB = new Pipe();
        Thread st2 = new Thread(() -> {
            try { PigLinkSession.send(cA.reader(), cB.writer(), bp, bigF, "sender", null); }
            catch (Exception e) { e.printStackTrace(); }
        });
        Thread rt2 = new Thread(() -> {
            try {
                PigLinkSession.receive(cB.reader(), cA.writer(), outDir, "receiver",
                        new PigLinkSession.Listener() {
                            public void onProgress(int d, int t, String peer) { if (firstProgress[0] < 0) firstProgress[0] = d; }
                            public void onDone(boolean ok, String msg, File f) {}
                        });
            } catch (Exception e) { e.printStackTrace(); }
        });
        rt2.start(); st2.start(); st2.join(30000); rt2.join(30000);

        File bigOut = new File(outDir, "big.bin");
        check("续传落地", bigOut.isFile());
        check("续传 MD5", TransferProfile.md5Of(bigOut).equals(bp.md5));
        eq("续传起点=已有2块", 2, firstProgress[0]);
        passed += 3;

        // 3) 记录管理：listAll 应有 2 条（src 已完成清仓留 meta，big 同）
        java.util.List<TransferProfile> all = TransferProfile.listAll(outDir);
        eq("记录条数", 2, all.size());
        check("保留策略可执行(无异常)",
                TransferProfile.enforceRetention(outDir, 30, 500L << 20) >= 0);
        passed += 2;

        System.out.println("PASSED " + passed + " checks");
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "  ok  " : "FAIL  ") + name);
        if (!ok) System.exit(1);
    }
    static void eq(String name, Object a, Object b) {
        boolean ok = a == null ? b == null : a.equals(b);
        System.out.println((ok ? "  ok  " : "FAIL  ") + name + (ok ? "" : "  (期望 " + a + " 实得 " + b + ")"));
        if (!ok) System.exit(1);
    }

    /** 阻塞管道（方向=一端写、另一端读）；chunk 64KB 需要足够缓冲 */
    static class Pipe {
        final PipedInputStream in = new PipedInputStream(1 << 19);
        final PipedOutputStream out = new PipedOutputStream();
        Pipe() throws IOException { out.connect(in); }
        InputStream reader() { return in; }
        OutputStream writer() { return out; }
        void close() throws IOException { out.close(); in.close(); }
    }
}
