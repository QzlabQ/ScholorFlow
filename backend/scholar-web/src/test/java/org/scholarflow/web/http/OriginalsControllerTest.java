package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.collection.api.OriginalRecord;
import org.scholarflow.collection.api.OriginalRecords;
import org.scholarflow.common.api.RequestContext;
import org.springframework.mock.web.MockHttpServletRequest;

class OriginalsControllerTest {
    private final OriginalRecords originals = mock(OriginalRecords.class);
    private final OriginalsController controller = new OriginalsController(originals);
    private final UUID recordId = UUID.randomUUID();

    @Test
    void returnsVersionSummaryWithoutStorageReference() {
        OriginalRecord record = record(true);
        when(originals.get(recordId)).thenReturn(Optional.of(record));
        var body = controller.getOriginal(recordId.toString(), request(Account.Role.reviewer));
        assertThat(body)
                .containsEntry("record_id", recordId)
                .containsEntry("source_id", record.sourceId())
                .containsEntry("batch_ids", record.batchIds())
                .containsEntry("digest", record.digest())
                .doesNotContainKeys("raw_ref", "bucket", "credentials");
    }

    @Test
    void restrictsRolesAndDisabledSources() {
        when(originals.get(recordId)).thenReturn(Optional.of(record(false)));
        assertThatThrownBy(
                        () ->
                                controller.getOriginal(
                                        recordId.toString(), request(Account.Role.researcher)))
                .isInstanceOfSatisfying(
                        ApiFailure.class,
                        failure ->
                                assertThat(failure.response(context()).getStatusCode().value())
                                        .isEqualTo(403));
        assertThatThrownBy(
                        () ->
                                controller.getOriginal(
                                        recordId.toString(), request(Account.Role.collector)))
                .isInstanceOfSatisfying(
                        ApiFailure.class,
                        failure ->
                                assertThat(failure.response(context()).getStatusCode().value())
                                        .isEqualTo(403));
        assertThat(controller.getOriginal(recordId.toString(), request(Account.Role.admin)))
                .containsKey("record_id");
    }

    private OriginalRecord record(boolean enabled) {
        return new OriginalRecord(
                recordId,
                UUID.randomUUID(),
                enabled,
                "https://example.org/1",
                Instant.parse("2026-12-01T00:00:00Z"),
                Instant.parse("2026-12-02T00:00:00Z"),
                "CC0",
                "source-1",
                List.of(UUID.randomUUID()),
                "a".repeat(64));
    }

    private static RequestContext context() {
        return new RequestContext(UUID.randomUUID(), "1.0", Optional.empty());
    }

    private static MockHttpServletRequest request(Account.Role role) {
        var request = new MockHttpServletRequest();
        var account = new Account(UUID.randomUUID(), "reader", "Reader", Set.of(role), true, 1);
        request.setAttribute(
                AuthenticatedSession.class.getName(),
                new AuthenticatedSession(
                        UUID.randomUUID(), account, Instant.now().plusSeconds(60), null));
        return request;
    }
}
