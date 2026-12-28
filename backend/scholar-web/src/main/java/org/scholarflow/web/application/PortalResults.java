package org.scholarflow.web.application;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import org.scholarflow.portal.api.PortalManagement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Protect the first response in a receipt so display text is never stored in clear text. */
@Component
public final class PortalResults {
    private static final String VERSION = "portal:v1:";
    private final TextEncryptor encryptor;
    private final ObjectMapper mapper;

    private record Snapshot(UUID owner, UUID key, String type, String payload) {}

    public PortalResults(
            @Value("${scholarflow.request-hmac-key}") String secret, ObjectMapper mapper) {
        if (secret.isBlank()) throw new IllegalStateException("SF_REQUEST_HMAC_KEY");
        String salt =
                HexFormat.of()
                        .formatHex(
                                ("scholarflow:portal:" + VERSION).getBytes(StandardCharsets.UTF_8));
        encryptor = Encryptors.delux(secret, salt);
        this.mapper = mapper;
    }

    public String saveSettings(UUID owner, UUID key, PortalManagement.Settings value) {
        return save(owner, key, "settings", value);
    }

    public PortalManagement.Settings settings(UUID owner, UUID key, String reference) {
        return read(owner, key, "settings", reference, PortalManagement.Settings.class);
    }

    public String saveItem(UUID owner, UUID key, PortalManagement.Item value) {
        return save(owner, key, "item", value);
    }

    public PortalManagement.Item item(UUID owner, UUID key, String reference) {
        return read(owner, key, "item", reference, PortalManagement.Item.class);
    }

    private String save(UUID owner, UUID key, String type, Object value) {
        return VERSION
                + encryptor.encrypt(
                        mapper.writeValueAsString(
                                new Snapshot(owner, key, type, mapper.writeValueAsString(value))));
    }

    private <T> T read(UUID owner, UUID key, String type, String reference, Class<T> result) {
        if (!reference.startsWith(VERSION)) throw new IllegalStateException("门户回执版本不支持");
        Snapshot snapshot =
                mapper.readValue(
                        encryptor.decrypt(reference.substring(VERSION.length())), Snapshot.class);
        if (!owner.equals(snapshot.owner())
                || !key.equals(snapshot.key())
                || !type.equals(snapshot.type())) throw new IllegalStateException("门户回执与请求不一致");
        return mapper.readValue(snapshot.payload(), result);
    }
}
