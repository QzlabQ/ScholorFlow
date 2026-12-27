package org.scholarflow.collection.domain;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.SourceException.Kind;

/** 上传入口的文件大小、扩展名及 UTF-8 校验；记录解析由文件读取任务完成。 */
public final class ImportFileRules {
    public static final int MAX_BYTES = 52_428_800;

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
        } catch (CharacterCodingException invalid) {
            throw new SourceException(Kind.INVALID_INPUT, "导入文件必须为 UTF-8");
        }
        return kind;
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
