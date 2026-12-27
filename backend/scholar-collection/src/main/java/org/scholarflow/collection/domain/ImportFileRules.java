package org.scholarflow.collection.domain;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.SourceException.Kind;
import tools.jackson.databind.ObjectMapper;

/** 上传入口的文件大小、扩展名及 UTF-8 校验；记录解析由文件读取任务完成。 */
public final class ImportFileRules {
    public static final int MAX_BYTES = 52_428_800;
    private static final ObjectMapper JSON = new ObjectMapper();

    private ImportFileRules() {}

    public static String validate(String filename, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new SourceException(Kind.INVALID_INPUT, "导入文件不能为空");
        }
        if (bytes.length > MAX_BYTES) {
            throw new SourceException(Kind.PAYLOAD_TOO_LARGE, "导入文件超过 50 MiB");
        }
        String kind = kind(filename);
        try {
            String text =
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes))
                            .toString();
            if (text.isBlank() || text.indexOf('\0') >= 0) {
                throw new SourceException(Kind.INVALID_INPUT, "导入文件内容无效");
            }
            if (kind.equals("jsonl")) validateJsonLines(text);
            else validateCsv(text);
        } catch (CharacterCodingException invalid) {
            throw new SourceException(Kind.INVALID_INPUT, "导入文件必须为 UTF-8");
        }
        return kind;
    }

    private static void validateJsonLines(String text) {
        String[] lines = text.split("\\r?\\n", -1);
        int count = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (i == 0 && line.startsWith("\uFEFF")) line = line.substring(1);
            if (i == lines.length - 1 && line.isEmpty()) continue;
            if (line.isBlank()) throw new SourceException(Kind.INVALID_INPUT, "JSON Lines 存在空行");
            try {
                var node = JSON.readTree(line);
                if (node == null || !node.isObject()) {
                    throw new SourceException(Kind.INVALID_INPUT, "JSON Lines 每行必须是对象");
                }
            } catch (SourceException invalid) {
                throw invalid;
            } catch (RuntimeException invalid) {
                throw new SourceException(Kind.INVALID_INPUT, "JSON Lines 内容无效");
            }
            count++;
        }
        if (count == 0) throw new SourceException(Kind.INVALID_INPUT, "导入文件不能为空");
    }

    private static void validateCsv(String text) {
        int columns = 1;
        int expected = -1;
        boolean quoted = false;
        boolean afterQuote = false;
        boolean atFieldStart = true;
        boolean rowHasContent = false;
        int rows = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (i == 0 && c == '\uFEFF') continue;
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') i++;
                    else {
                        quoted = false;
                        afterQuote = true;
                    }
                }
                rowHasContent = true;
                continue;
            }
            if (c == '"') {
                if (!atFieldStart || afterQuote)
                    throw new SourceException(Kind.INVALID_INPUT, "CSV 引号位置无效");
                quoted = true;
                atFieldStart = false;
                rowHasContent = true;
            } else if (c == ',') {
                columns++;
                atFieldStart = true;
                afterQuote = false;
                rowHasContent = true;
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                if (rowHasContent) {
                    if (expected == -1) expected = columns;
                    else if (columns != expected)
                        throw new SourceException(Kind.INVALID_INPUT, "CSV 列数不一致");
                    rows++;
                }
                columns = 1;
                atFieldStart = true;
                afterQuote = false;
                rowHasContent = false;
            } else {
                if (afterQuote) throw new SourceException(Kind.INVALID_INPUT, "CSV 引号后内容无效");
                atFieldStart = false;
                rowHasContent = true;
            }
        }
        if (quoted) throw new SourceException(Kind.INVALID_INPUT, "CSV 引号未闭合");
        if (rowHasContent) {
            if (expected != -1 && columns != expected)
                throw new SourceException(Kind.INVALID_INPUT, "CSV 列数不一致");
            rows++;
        }
        if (rows == 0) throw new SourceException(Kind.INVALID_INPUT, "CSV 内容为空");
    }

    private static String kind(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new SourceException(Kind.UNSUPPORTED_MEDIA_TYPE, "导入文件格式无效");
        }
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".csv")) return "csv";
        if (lower.endsWith(".jsonl")) return "jsonl";
        throw new SourceException(Kind.UNSUPPORTED_MEDIA_TYPE, "仅支持 CSV 或 JSON Lines");
    }
}
