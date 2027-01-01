package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.ProgressCallback;

import java.util.ArrayList;
import java.util.List;

/**
 * CAB 格式处理器 (.cab) — 占位
 * <p>
 * CAB (Windows Cabinet) 格式暂无成熟的 Java 库
 * 后续可通过 native 实现或集成第三方库
 */
public class CabHandler implements IFormatHandler {

    @Override
    public CompressFormat getFormat() { return CompressFormat.CAB; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        callback.onComplete(outputPath, false, "CAB 不支持压缩，请用 ZIP 或 7z");
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        callback.onComplete(outputPath, false,
            "CAB 解压尚未实现 (需要 native 库支持)。可用 7z 在电脑上解压后传入手机。");
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        return new ArrayList<>();
    }
}
