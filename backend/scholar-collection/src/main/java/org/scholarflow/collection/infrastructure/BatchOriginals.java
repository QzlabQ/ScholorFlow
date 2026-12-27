package org.scholarflow.collection.infrastructure;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeSet;
import java.util.UUID;
import org.scholarflow.collection.api.BatchCommits.Row;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.processing.api.ProcessingResult.Status;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 存储键按原始字节区分，去重摘要按来源载荷计算。两者都不包含任务位置或平台读取时间。 */
final class BatchOriginals {
    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .build();
    private final ObjectStorage storage;

    BatchOriginals(ObjectStorage storage) {
        this.storage = storage;
    }

    ObjectReference save(UUID source, byte[] payload) throws IOException {
        var key = key(source, payload);
        var saved = storage.put(key, new ByteArrayInputStream(payload), "application/octet-stream");
        if (saved.area() != ObjectReference.Area.SOURCE || !key.equals(saved.key()))
            throw new IOException("原件存储返回的引用不符");
        return saved;
    }

    private static String key(UUID source, byte[] payload) {
        return "records/" + source + "/" + digest(payload);
    }

    String verify(UUID source, Row row) throws IOException {
        var ref = row.result().rawRecordRef();
        if (!ref.key().startsWith("records/" + source + "/")) throw new IOException("原件不属于当前来源");
        byte[] raw;
        try (var input = storage.open(ref)) {
            raw = input.readAllBytes();
        }
        if (!key(source, raw).equals(ref.key())) throw new IOException("原件内容与存储引用不符");
        // 解析失败的原始行可以不是 JSON，仍能通过 processing_entry 查到它。
        if (row.result().status() == Status.REJECTED) return null;
        return canonicalDigest(raw);
    }

    static String canonicalDigest(byte[] raw) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
        try {
            var root = JSON.readTree(text);
            if (root == null || root.isMissingNode()) throw new IOException("缺少来源载荷");
            return digest(JSON.writeValueAsBytes(sorted(root)));
        } catch (JacksonException invalid) {
            throw new IOException("来源载荷不是单条有效 JSON");
        }
    }

    private static JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            var result = JSON.createObjectNode();
            for (String name : new TreeSet<>(node.propertyNames()))
                result.set(name, sorted(node.get(name)));
            return result;
        }
        if (node.isArray()) {
            var result = JSON.createArrayNode();
            node.values().forEach(value -> result.add(sorted(value)));
            return result;
        }
        return node;
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
