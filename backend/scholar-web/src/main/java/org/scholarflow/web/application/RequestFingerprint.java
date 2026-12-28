package org.scholarflow.web.application;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.scholarflow.web.application.WriteReceipts.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public final class RequestFingerprint {
    /** 只持有带密钥的内容指纹，不保留正文或附件。 */
    public static final class Content {
        private final byte[] bytes;

        private Content(byte[] bytes) {
            this.bytes = bytes;
        }
    }

    private final SecretKeySpec key;
    private final ObjectMapper mapper;

    public RequestFingerprint(
            @Value("${scholarflow.request-hmac-key}") String secret, ObjectMapper mapper) {
        if (secret.isBlank()) throw new IllegalStateException("SF_REQUEST_HMAC_KEY");
        key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.mapper = mapper;
    }

    /** 使用已校验的业务字段，排除请求编号、Cookie 及防伪头。 */
    public Content json(JsonNode body) {
        Mac mac = mac();
        field(mac, "json");
        return new Content(
                mac.doFinal(mapper.writeValueAsBytes(canonical(Objects.requireNonNull(body)))));
    }

    /** 流由调用方关闭。fields 包含影响处理结果的业务字段及文件元数据。 */
    public Content upload(JsonNode fields, InputStream file) throws IOException {
        Mac mac = mac();
        field(mac, "upload");
        mac.update(json(fields).bytes);
        byte[] buffer = new byte[8192];
        for (int n; (n = file.read(buffer)) != -1; ) mac.update(buffer, 0, n);
        return new Content(mac.doFinal());
    }

    String principal(Principal principal) {
        return switch (principal) {
            case Account a -> "account:" + a.accountId();
            case Guest g -> {
                Mac mac = mac();
                field(mac, "guest");
                field(mac, g.contextId().toString());
                yield "guest:" + HexFormat.of().formatHex(mac.doFinal());
            }
        };
    }

    String digest(Request request, Content content) {
        Mac mac = mac();
        field(mac, "write");
        field(mac, request.operation());
        field(mac, request.method());
        field(mac, request.path());
        field(mac, Objects.toString(request.expectedVersion(), ""));
        return HexFormat.of().formatHex(mac.doFinal(content.bytes));
    }

    /** 匿名回执凭据由服务端密钥派生，重放同一受理请求时可原样重新交付。 */
    public String receiptToken(UUID receiptNo) {
        Mac mac = mac();
        field(mac, "correction-receipt-token");
        field(mac, Objects.requireNonNull(receiptNo).toString());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal());
    }

    public String receiptDigest(String token) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            Objects.requireNonNull(token)
                                                    .getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Cannot initialize receipt digest");
        }
    }

    private Mac mac() {
        try {
            Mac mac = Mac.getInstance(key.getAlgorithm());
            mac.init(key);
            return mac;
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot initialize request HMAC");
        }
    }

    private static void field(Mac mac, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        mac.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        mac.update(bytes);
    }

    private JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            var result = mapper.createObjectNode();
            for (String name : new TreeSet<>(node.propertyNames()))
                result.set(name, canonical(node.get(name)));
            return result;
        }
        if (node.isArray()) {
            var result = mapper.createArrayNode();
            node.values().forEach(value -> result.add(canonical(value)));
            return result;
        }
        return node;
    }
}
