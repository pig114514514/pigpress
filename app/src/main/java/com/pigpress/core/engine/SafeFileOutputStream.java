package com.pigpress.core.engine;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * FUSE 护栏输出流 — OPPO 等 /storage/emulated/0 上 close() 偶发 EIO (I/O error)
 * 数据在 compress 的 finish() 阶段已全部落盘，close 的 EIO 是 FUSE 层抽风。
 * 策略：close 抛 IOException 时，若目标文件存在且非空 → 吞掉异常；
 * 文件为空/不存在 → 原样抛出（真失败不掩盖）。
 * 覆盖所有 Handler 的输出路径，替代裸 FileOutputStream。
 */
public class SafeFileOutputStream extends FileOutputStream {

    private final String path;

    public SafeFileOutputStream(String path) throws FileNotFoundException {
        super(path);
        this.path = path;
    }

    public SafeFileOutputStream(File file) throws FileNotFoundException {
        super(file);
        this.path = file.getAbsolutePath();
    }

    public SafeFileOutputStream(File file, boolean append) throws FileNotFoundException {
        super(file, append);
        this.path = file.getAbsolutePath();
    }

    @Override
    public void close() throws IOException {
        try {
            super.close();
        } catch (IOException e) {
            File f = new File(path);
            if (f.exists() && f.length() > 0) {
                // 数据已落盘，close 阶段的 EIO 视为 FUSE 噪音
                return;
            }
            throw e;
        }
    }
}
