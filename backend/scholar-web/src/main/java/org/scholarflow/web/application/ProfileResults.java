package org.scholarflow.web.application;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import org.scholarflow.auth.api.AccountProfiles.Profile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** 后续编辑不能改变旧请求的返回结果。按账号和请求键保护首次结果，避免在回执中写入明文联系方式。 */
@Component
final class ProfileResults {
    private static final String VERSION = "profile:v1:";
    private final TextEncryptor encryptor;
    private final ObjectMapper mapper;

    private record Snapshot(UUID requestKey, Profile profile) {}

    ProfileResults(@Value("${scholarflow.request-hmac-key}") String secret, ObjectMapper mapper) {
        if (secret.isBlank()) throw new IllegalStateException("SF_REQUEST_HMAC_KEY");
        // 每个版本只在应用启动时派生一次专用密钥，账号和请求键由加密快照一并保护。
        String salt =
                HexFormat.of()
                        .formatHex(
                                ("scholarflow:updateProfile:" + VERSION)
                                        .getBytes(StandardCharsets.UTF_8));
        this.encryptor = Encryptors.delux(secret, salt);
        this.mapper = mapper;
    }

    String save(Profile profile, UUID key) {
        return VERSION + encryptor.encrypt(mapper.writeValueAsString(new Snapshot(key, profile)));
    }

    Profile read(UUID accountId, UUID key, String reference) {
        if (!reference.startsWith(VERSION)) throw new IllegalStateException("资料回执版本不支持");
        var snapshot =
                mapper.readValue(
                        encryptor.decrypt(reference.substring(VERSION.length())), Snapshot.class);
        if (!accountId.equals(snapshot.profile().account().id())
                || !key.equals(snapshot.requestKey()))
            throw new IllegalStateException("资料回执与请求不一致");
        return snapshot.profile();
    }
}
