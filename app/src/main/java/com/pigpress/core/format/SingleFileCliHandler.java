package com.pigpress.core.format;

import com.pigpress.core.config.CompressConfig;
import com.pigpress.core.config.CompressFormat;
import com.pigpress.core.engine.ArchiveEntry;
import com.pigpress.core.engine.CliTool;
import com.pigpress.core.engine.CompressCancelledException;
import com.pigpress.core.engine.IFormatHandler;
import com.pigpress.core.engine.NativeTools;
import com.pigpress.core.engine.ProgressCallback;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 单文件 CLI 工具基类
 * <p>
 * 压缩/解压都通过 "-c" 输出到 stdout，由 CliTool 接管落盘，
 * 统一获得进度、取消、半成品清理。子类只负责拼命令行参数。
 */
public abstract class SingleFileCliHandler implements IFormatHandler {

    /** 工具名（对应 nativeLibraryDir 里的 libpigpress_<toolName>.so） */
    protected abstract String toolName();

    /** 本格式扩展名（含点，如 ".bz3"） */
    protected abstract String extension();

    /** 压缩完整命令 */
    protected abstract List<String> compressCommand(String inputPath, CompressConfig config);

    /** 解压完整命令 */
    protected abstract List<String> extractCommand(String inputPath);

    /** 引擎就绪日志 */
    protected abstract String engineInfo(CompressConfig config);

    /** 压缩输出/输入体积比粗略估计（进度分母用） */
    protected abstract double outputRatioHint();

    /** 解压输出/输入体积比粗略估计（进度分母用） */
    protected double decompressRatioHint() { return 3.0; }

    @Override
    public void compress(String inputPath, String outputPath, CompressConfig config, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            callback.onComplete(outputPath, false, "输入文件不存在");
            return;
        }
        if (inputFile.isDirectory()) {
            callback.onComplete(outputPath, false,
                    getFormat().getDisplayName() + " 不支持目录，请先用 TAR 打包");
            return;
        }
        if (!NativeTools.available(toolName())) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool(toolName()));
            return;
        }

        long inSize = inputFile.length();
        callback.onLog(engineInfo(config));

        try {
            CliTool.CliResult r = CliTool.run(compressCommand(inputPath, config), new File(outputPath),
                    callback, getFormat().getDisplayName() + " 压缩中", (long) (inSize * outputRatioHint()));
            if (!r.ok() || r.writtenBytes == 0) {
                // writtenBytes==0 防御：snzip 类工具对未知后缀/空流会 rc=0 零输出（v1.34.2 教训）
                callback.onComplete(outputPath, false, (r.ok() ? "引擎零输出" : "退出码 " + r.exitCode)
                        + (r.stderr.isEmpty() ? "" : "\n" + CliTool.tail(r.stderr)));
                return;
            }
            callback.onComplete(outputPath, true, null);
        } catch (CompressCancelledException e) {
            callback.onComplete(outputPath, false, "已取消");
        } catch (Exception e) {
            callback.onComplete(outputPath, false, e.getMessage());
        }
    }

    @Override
    public void extract(String inputPath, String outputPath, ProgressCallback callback) {
        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            callback.onComplete(outputPath, false, "输入文件不存在");
            return;
        }
        if (!NativeTools.available(toolName())) {
            callback.onComplete(outputPath, false, "原生引擎缺失: " + NativeTools.tool(toolName()));
            return;
        }

        // 输出文件名推导：剥掉本格式扩展名（与 GzipHandler 同款逻辑）
        String originalName = inputPath;
        String ext = extension().toLowerCase();
        if (originalName.toLowerCase().endsWith(ext)) {
            originalName = originalName.substring(0, originalName.length() - ext.length());
        }

        File outFile = new File(outputPath);
        if (outFile.isDirectory()) {
            outFile = new File(outputPath, new File(originalName).getName());
        }

        long inSize = inputFile.length();
        callback.onLog(getFormat().getDisplayName() + " 引擎就绪 (CLI)");

        try {
            CliTool.CliResult r = CliTool.run(extractCommand(inputPath), outFile,
                    callback, getFormat().getDisplayName() + " 解压中", (long) (inSize * decompressRatioHint()));
            if (!r.ok() || r.writtenBytes == 0) {
                // writtenBytes==0 防御：坏流（如裸流头 .sz）会 rc=0 零输出还报成功（v1.34.2 教训）
                callback.onComplete(outFile.getAbsolutePath(), false,
                        (r.ok() ? "引擎零输出（源文件可能是残包/空流，或后缀不被引擎识别）"
                                : "退出码 " + r.exitCode)
                        + (r.stderr.isEmpty() ? "" : "\n" + CliTool.tail(r.stderr)));
                return;
            }
            callback.onComplete(outFile.getAbsolutePath(), true, null);
        } catch (CompressCancelledException e) {
            callback.onComplete(outFile.getAbsolutePath(), false, "已取消");
        } catch (Exception e) {
            callback.onComplete(outFile.getAbsolutePath(), false, e.getMessage());
        }
    }

    @Override
    public List<ArchiveEntry> listEntries(String archivePath) {
        List<ArchiveEntry> list = new ArrayList<>();
        String name = archivePath;
        String ext = extension().toLowerCase();
        if (name.toLowerCase().endsWith(ext)) {
            name = name.substring(0, name.length() - ext.length());
        }
        list.add(new ArchiveEntry(new File(name).getName(), -1, -1, false, 0));
        return list;
    }
}
