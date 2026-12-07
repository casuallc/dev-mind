package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;

import java.io.ByteArrayInputStream;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * CAP-119 FR-02：格式白名单 + 实际内容校验。后缀不可信，必须与字节结构一致；
 * 旧二进制 Office 格式首版明确拒绝并提示转换。文本拒绝 NUL 字节（防二进制伪装）。
 */
public final class KnowledgeFileSupport {

    public static final Set<String> SUPPORTED = Set.of("pdf", "docx", "pptx", "xlsx", "md", "txt");
    public static final Set<String> LEGACY = Set.of("doc", "ppt", "xls");

    private KnowledgeFileSupport() {
    }

    public static String extensionOf(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 文件格式：按后缀映射到解析格式；不支持/旧格式直接 400。 */
    public static String formatOfFile(String originalName) {
        String ext = extensionOf(originalName);
        if (LEGACY.contains(ext)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "首版不支持 ." + ext + " 旧格式，请另存为 .docx/.pptx/.xlsx 或 PDF 后重新提交");
        }
        if (!SUPPORTED.contains(ext)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "不支持的文件格式: ." + (ext.isEmpty() ? "(无后缀)" : ext)
                            + "；支持 .docx/.pdf/.pptx/.xlsx/.md/.txt");
        }
        return ext.toUpperCase(Locale.ROOT);
    }

    /** 文本提交格式：MD/TXT；其它格式（PDF 等）只能走文件。 */
    public static String formatOfText(String format) {
        if (format == null || format.isBlank()) {
            return "TXT";
        }
        String f = format.trim().toUpperCase(Locale.ROOT);
        if (!"MD".equals(f) && !"TXT".equals(f)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "文本提交仅支持 MD/TXT，其他格式请上传文件");
        }
        return f;
    }

    /** 校验实际字节与声明格式一致。 */
    public static void validateContent(String format, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "提交内容为空");
        }
        switch (format) {
            case "PDF" -> {
                if (bytes.length < 5 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D'
                        || bytes[3] != 'F' || bytes[4] != '-') {
                    throw new DevMindException(ErrorCode.BAD_REQUEST, "文件后缀为 PDF，但内容不是有效 PDF");
                }
            }
            case "DOCX" -> requireZipEntry(bytes, "word/document.xml", "DOCX");
            case "PPTX" -> requireZipEntry(bytes, "ppt/presentation.xml", "PPTX");
            case "XLSX" -> requireZipEntry(bytes, "xl/workbook.xml", "XLSX");
            case "MD", "TXT" -> {
                for (byte b : bytes) {
                    if (b == 0) {
                        throw new DevMindException(ErrorCode.BAD_REQUEST, "文本格式文件包含二进制内容");
                    }
                }
            }
            default -> throw new DevMindException(ErrorCode.BAD_REQUEST, "不支持的格式: " + format);
        }
    }

    private static void requireZipEntry(byte[] bytes, String required, String label) {
        if (bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K') {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "文件后缀为 " + label + "，但内容不是有效 OOXML 压缩包");
        }
        boolean contentTypes = false;
        boolean target = false;
        int entries = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > 20_000) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST, "OOXML 压缩包条目过多");
                }
                String name = entry.getName();
                if ("[Content_Types].xml".equals(name)) {
                    contentTypes = true;
                } else if (required.equals(name)) {
                    target = true;
                }
                if (contentTypes && target) {
                    return;
                }
            }
        } catch (DevMindException e) {
            throw e;
        } catch (Exception e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "OOXML 压缩包读取失败: " + e.getMessage());
        }
        throw new DevMindException(ErrorCode.BAD_REQUEST,
                "文件后缀为 " + label + "，但缺少 " + required + "，内容与格式不符");
    }
}
