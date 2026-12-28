package org.scholarflow.web.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.scholarflow.common.api.ApplicationError.Code;
import org.scholarflow.web.http.ApiFailure;
import org.springframework.mock.web.MockMultipartFile;

class ProofFileTest {
    @Test
    void identifiesAllowedTypesFromTheirSignatures() {
        assertThat(read("proof.pdf", new byte[] {'%', 'P', 'D', 'F', '-', '1'}).mediaType())
                .isEqualTo("application/pdf");
        assertThat(
                        read(
                                        "proof.png",
                                        new byte[] {
                                            (byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a
                                        })
                                .mediaType())
                .isEqualTo("image/png");
        assertThat(
                        read(
                                        "proof.jpg",
                                        new byte[] {
                                            (byte) 0xff,
                                            (byte) 0xd8,
                                            (byte) 0xff,
                                            1,
                                            (byte) 0xff,
                                            (byte) 0xd9
                                        })
                                .mediaType())
                .isEqualTo("image/jpeg");
    }

    @Test
    void rejectsUnsupportedOrMismatchedContentAndEmptyFiles() {
        assertThatThrownBy(() -> read("proof.pdf", new byte[] {'n', 'o'}))
                .isInstanceOf(ApiFailure.class)
                .extracting("code")
                .isEqualTo(Code.UNSUPPORTED_MEDIA_TYPE);
        assertThatThrownBy(() -> read("proof.pdf", new byte[0]))
                .isInstanceOf(ApiFailure.class)
                .extracting("code")
                .isEqualTo(Code.INVALID_INPUT);
    }

    @Test
    void rejectsFilesOverTenMebibytesBeforeReadingThem() {
        var file =
                new MockMultipartFile(
                        "file", "large.pdf", "application/pdf", new byte[ProofFile.MAX_SIZE + 1]);

        assertThatThrownBy(() -> ProofFile.read(file))
                .isInstanceOf(ApiFailure.class)
                .extracting("code")
                .isEqualTo(Code.PAYLOAD_TOO_LARGE);
    }

    private static ProofFile read(String filename, byte[] bytes) {
        return ProofFile.read(new MockMultipartFile("file", filename, "text/plain", bytes));
    }
}
