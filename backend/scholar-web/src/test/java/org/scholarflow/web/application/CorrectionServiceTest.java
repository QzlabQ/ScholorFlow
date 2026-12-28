package org.scholarflow.web.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.web.application.WriteReceipts.Guest;
import org.scholarflow.web.application.WriteReceipts.Request;
import org.scholarflow.web.application.WriteReceipts.Result;
import tools.jackson.databind.ObjectMapper;

class CorrectionServiceTest {
    @Test
    void idempotentReplayKeepsOriginalSubmissionStateAfterRequestProgresses() {
        var store = mock(CorrectionStore.class);
        var writes = mock(WriteReceipts.class);
        var fingerprints = new RequestFingerprint("test-request-key", new ObjectMapper());
        var service = new CorrectionService(store, writes, fingerprints);
        UUID receiptNo = UUID.randomUUID();
        var request =
                new Request(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "reportIssue",
                        "POST",
                        "/api/v1/corrections",
                        1L);
        var principal = new Guest(UUID.randomUUID());
        var content = fingerprints.json(new ObjectMapper().createObjectNode());

        when(writes.execute(any(), any(), any(), any(), any()))
                .thenReturn(
                        new WriteReceipts.Outcome(
                                request.requestId(), new Result(201, receiptNo), true));
        when(store.receiptByCorrectionId(any()))
                .thenReturn(
                        java.util.Optional.of(
                                new CorrectionStore.Receipt(
                                        UUID.randomUUID(), receiptNo, "processing")));

        var result =
                service.submit(
                        request,
                        principal,
                        content,
                        new CorrectionService.Draft(
                                "scholar",
                                UUID.randomUUID(),
                                1,
                                "metadata",
                                "check this record",
                                "https://example.org/evidence"));

        assertThat(result.receiptNo()).isEqualTo(receiptNo);
        assertThat(result.state()).isEqualTo("submitted");
        assertThat(result.receiptToken()).isEqualTo(fingerprints.receiptToken(receiptNo));
        verify(store, never()).receiptByCorrectionId(any());
    }
}
