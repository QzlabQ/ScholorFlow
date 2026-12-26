package org.scholarflow.collection.infrastructure;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.collection.api.BatchCommits;
import org.scholarflow.collection.api.TaskLeases;
import org.scholarflow.common.api.ObjectReference;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.processing.api.ProcessingResult;

class BatchOriginalsTest {
    private String digest(String input) throws IOException {
        return BatchOriginals.canonicalDigest(input.getBytes(UTF_8));
    }

    @Test
    void sortsNestedKeysAndPreservesNullsArrayOrderTypesAndDecimals() throws Exception {
        String canonical = "{\"a\":[{\"x\":null,\"y\":\"学者\"},1],\"b\":true}";
        assertThat(digest("{ \"b\":true, \"a\":[{\"y\":\"学者\",\"x\":null},1]}"))
                .isEqualTo(
                        HexFormat.of()
                                .formatHex(
                                        MessageDigest.getInstance("SHA-256")
                                                .digest(canonical.getBytes(UTF_8))));
        assertThat(digest("[1,2]")).isNotEqualTo(digest("[2,1]"));
        assertThat(digest("[1]")).isNotEqualTo(digest("[\"1\"]"));
        assertThat(digest("{\"a\":null}")).isNotEqualTo(digest("{}"));
        assertThat(digest("[123456789012345.68]")).isNotEqualTo(digest("[123456789012345.69]"));
    }

    @Test
    void checksOwnershipAndContentEvenForRejectedRows() throws Exception {
        var storage = mock(ObjectStorage.class);
        var originals = new BatchOriginals(storage);
        var source = UUID.randomUUID();
        var ref =
                new ObjectReference(
                        ObjectReference.Area.SOURCE, "records/" + source + "/" + "a".repeat(64));
        var location = new ProcessingResult.Location(UUID.randomUUID(), UUID.randomUUID(), 1);
        var row =
                new BatchCommits.Row(
                        new ProcessingResult(
                                location,
                                ProcessingResult.Status.REJECTED,
                                null,
                                List.of(),
                                List.of(new ProcessingResult.Issue("SCHEMA_INVALID", "bad row")),
                                ref,
                                "v1"));
        assertThatThrownBy(() -> originals.verify(UUID.randomUUID(), row))
                .isInstanceOf(IOException.class);
        verifyNoInteractions(storage);
        when(storage.open(ref)).thenReturn(new ByteArrayInputStream("changed".getBytes(UTF_8)));
        assertThatThrownBy(() -> originals.verify(source, row)).isInstanceOf(IOException.class);
        when(storage.put(anyString(), any(), anyString()))
                .thenReturn(new ObjectReference(ObjectReference.Area.PROOF, "mismatch"));
        assertThatThrownBy(() -> originals.save(source, new byte[] {1}))
                .isInstanceOf(IOException.class);
        var lease = new TaskLeases.Lease(location.taskId(), source, UUID.randomUUID(), null);
        assertThatThrownBy(
                        () ->
                                new BatchCommits.Batch(
                                        lease,
                                        location.batchId(),
                                        1,
                                        null,
                                        "p2",
                                        List.of(row, row)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new BatchCommits.Batch(
                                        lease, UUID.randomUUID(), 1, null, "p2", List.of(row)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void progressObjectsDoNotExposeResumeTokens() {
        var id = UUID.randomUUID();
        var lease =
                new TaskLeases.Lease(
                        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "private-start");
        var batch =
                new BatchCommits.Batch(lease, id, 1, lease.checkpoint(), "private-next", List.of());
        var receipt = new BatchCommits.Committed(id, 1, batch.next());
        assertThat(lease.toString()).doesNotContain("private", lease.leaseId().toString());
        assertThat(batch.toString()).doesNotContain("private");
        assertThat(receipt.toString()).doesNotContain("private");
    }

    @Test
    void refusesAmbiguousPayloadWithoutIncludingItsContents() {
        for (String text : new String[] {"", "{\"private\":1,\"private\":2}", "{} {}", "private"}) {
            assertThatThrownBy(() -> digest(text))
                    .isInstanceOf(IOException.class)
                    .hasMessageNotContaining("private");
        }
        assertThatThrownBy(() -> BatchOriginals.canonicalDigest(new byte[] {(byte) 0xff}))
                .isInstanceOf(IOException.class);
    }
}
