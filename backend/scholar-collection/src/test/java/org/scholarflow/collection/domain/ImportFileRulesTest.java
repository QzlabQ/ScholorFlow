package org.scholarflow.collection.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.SourceException.Kind;

class ImportFileRulesTest {
    @Test
    void acceptsUtf8CsvAndJsonLines() {
        assertThat(
                        ImportFileRules.validate(
                                "works.csv", "id,title\n1,论文\n".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("csv");
        assertThat(
                        ImportFileRules.validate(
                                "works.jsonl", "{\"id\":1}\n".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("jsonl");
    }

    @Test
    void rejectsUnsupportedAndInvalidContent() {
        assertThatThrownBy(
                        () ->
                                ImportFileRules.validate(
                                        "works.exe", "x".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(SourceException.class)
                .extracting("kind")
                .isEqualTo(Kind.UNSUPPORTED_MEDIA_TYPE);
        assertThatThrownBy(
                        () ->
                                ImportFileRules.validate(
                                        "works.csv", new byte[] {(byte) 0xc3, (byte) 0x28}))
                .isInstanceOf(SourceException.class)
                .extracting("kind")
                .isEqualTo(Kind.INVALID_INPUT);
        assertThatThrownBy(() -> ImportFileRules.validate("works.csv", new byte[0]))
                .isInstanceOf(SourceException.class)
                .extracting("kind")
                .isEqualTo(Kind.INVALID_INPUT);
        for (String invalid :
                java.util.List.of("{bad json}\n", "[]\n", "{\"id\":1}\n\n{\"id\":2}")) {
            assertThatThrownBy(
                            () ->
                                    ImportFileRules.validate(
                                            "works.jsonl",
                                            invalid.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(SourceException.class)
                    .extracting("kind")
                    .isEqualTo(Kind.INVALID_INPUT);
        }
        for (String invalid :
                java.util.List.of(
                        "id,title\n1,\"unclosed", "id,title\n1,x,y", "id,title\n1,\"x\"extra")) {
            assertThatThrownBy(
                            () ->
                                    ImportFileRules.validate(
                                            "works.csv", invalid.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(SourceException.class)
                    .extracting("kind")
                    .isEqualTo(Kind.INVALID_INPUT);
        }
    }

    @Test
    void rejectsFilesOverFiftyMebibytes() {
        assertThatThrownBy(
                        () ->
                                ImportFileRules.validate(
                                        "works.csv", new byte[ImportFileRules.MAX_BYTES + 1]))
                .isInstanceOf(SourceException.class)
                .extracting("kind")
                .isEqualTo(Kind.PAYLOAD_TOO_LARGE);
    }
}
