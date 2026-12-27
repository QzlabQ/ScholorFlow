package org.scholarflow.web.application;

import static org.scholarflow.common.api.ApplicationError.Code.INVALID_INPUT;
import static org.scholarflow.common.api.ApplicationError.Code.PAYLOAD_TOO_LARGE;
import static org.scholarflow.common.api.ApplicationError.Code.UNSUPPORTED_MEDIA_TYPE;

import java.io.IOException;
import java.util.Arrays;
import org.scholarflow.web.http.ApiFailure;
import org.springframework.web.multipart.MultipartFile;

/** A bounded upload whose media type was identified from the file signature. */
public final class ProofFile {
    public static final int MAX_SIZE = 10 * 1024 * 1024;

    private final byte[] bytes;
    private final String mediaType;
    private final String extension;

    private ProofFile(byte[] bytes, String mediaType, String extension) {
        this.bytes = bytes.clone();
        this.mediaType = mediaType;
        this.extension = extension;
    }

    public static ProofFile read(MultipartFile file) {
        if (file.getSize() > MAX_SIZE) throw new ApiFailure(PAYLOAD_TOO_LARGE, "证明文件不能超过 10 MiB");
        final byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException failure) {
            throw new ClaimWrites.ProofUnavailable();
        }
        if (bytes.length == 0) throw new ApiFailure(INVALID_INPUT, "证明文件不能为空");
        if (bytes.length > MAX_SIZE) throw new ApiFailure(PAYLOAD_TOO_LARGE, "证明文件不能超过 10 MiB");

        if (startsWith(bytes, new byte[] {'%', 'P', 'D', 'F', '-'}))
            return new ProofFile(bytes, "application/pdf", "pdf");
        if (startsWith(bytes, new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a}))
            return new ProofFile(bytes, "image/png", "png");
        if (startsWith(bytes, new byte[] {(byte) 0xff, (byte) 0xd8, (byte) 0xff})
                && endsWith(bytes, new byte[] {(byte) 0xff, (byte) 0xd9}))
            return new ProofFile(bytes, "image/jpeg", "jpg");
        throw new ApiFailure(UNSUPPORTED_MEDIA_TYPE, "只接受 PDF、PNG 或 JPEG 证明文件");
    }

    public byte[] bytes() {
        return bytes.clone();
    }

    public String mediaType() {
        return mediaType;
    }

    public String extension() {
        return extension;
    }

    public int sizeBytes() {
        return bytes.length;
    }

    private static boolean startsWith(byte[] value, byte[] prefix) {
        return value.length >= prefix.length
                && Arrays.equals(value, 0, prefix.length, prefix, 0, prefix.length);
    }

    private static boolean endsWith(byte[] value, byte[] suffix) {
        return value.length >= suffix.length
                && Arrays.equals(
                        value,
                        value.length - suffix.length,
                        value.length,
                        suffix,
                        0,
                        suffix.length);
    }
}
