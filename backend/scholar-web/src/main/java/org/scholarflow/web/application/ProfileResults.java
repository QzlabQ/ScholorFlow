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
    private final String secret;
    private final ObjectMapper mapper;

    ProfileResults(@Value("${scholarflow.request-hmac-key}") String secret, ObjectMapper mapper) {
        this.secret = secret;
        this.mapper = mapper;
    }

    String save(Profile profile, UUID key) {
        return encryptor(profile.account().id(), key).encrypt(mapper.writeValueAsString(profile));
    }

    Profile read(UUID accountId, UUID key, String reference) {
        return mapper.readValue(encryptor(accountId, key).decrypt(reference), Profile.class);
    }

    private TextEncryptor encryptor(UUID accountId, UUID key) {
        String scope = "updateProfile:v1:" + accountId + ":" + key;
        return Encryptors.delux(
                secret, HexFormat.of().formatHex(scope.getBytes(StandardCharsets.UTF_8)));
    }
}
