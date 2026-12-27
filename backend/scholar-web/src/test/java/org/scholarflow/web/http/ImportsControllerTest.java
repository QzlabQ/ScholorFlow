package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.scholarflow.auth.api.Account;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.collection.api.ImportFile;
import org.scholarflow.collection.api.ImportFiles;
import org.scholarflow.common.api.Operator;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.web.application.RequestFingerprint;
import org.scholarflow.web.application.WriteReceipts;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.ObjectMapper;

class ImportsControllerTest {
    private final ImportFiles imports = mock(ImportFiles.class);
    private final WriteReceipts receipts = mock(WriteReceipts.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final ImportsController controller =
            new ImportsController(
                    imports, receipts, new RequestFingerprint("test-key", mapper), mapper);
    private final UUID sourceId = UUID.randomUUID();
    private final UUID uploaderId = UUID.randomUUID();

    @Test
    void uploadReturnsReceiptWithoutStorageReference() throws Exception {
        UUID importId = UUID.randomUUID();
        byte[] content = "id,title\n1,work\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ImportFile saved = new ImportFile(importId, sourceId, uploaderId, content.length, "csv");
        when(imports.save(
                        any(),
                        eq(sourceId),
                        eq(uploaderId),
                        eq("csv"),
                        eq((long) content.length),
                        any()))
                .thenReturn(saved);
        when(imports.get(sourceId, importId)).thenReturn(Optional.of(saved));
        when(receipts.execute(any(), any(), any(), any(), any()))
                .thenAnswer(
                        call -> {
                            @SuppressWarnings("unchecked")
                            Function<String, WriteReceipts.Result> action = call.getArgument(4);
                            return new WriteReceipts.Outcome(
                                    UUID.randomUUID(), action.apply("request"), false);
                        });

        var response =
                controller.importFile(
                        sourceId.toString(),
                        new MockMultipartFile("file", "works.csv", "text/csv", content),
                        request(uploaderId, Account.Role.collector));
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(response.getBody())
                .containsEntry("import_id", importId)
                .containsEntry("source_id", sourceId)
                .doesNotContainKeys("raw_ref", "credentials");
        assertThat(response.getHeaders().getFirst("Location"))
                .isEqualTo("/api/v1/sources/" + sourceId + "/imports/" + importId);
    }

    @Test
    void crossSourceAndOtherUploaderCannotRead() {
        UUID importId = UUID.randomUUID();
        ImportFile saved = new ImportFile(importId, sourceId, uploaderId, 8, "csv");
        when(imports.get(sourceId, importId)).thenReturn(Optional.of(saved));
        assertThatThrownBy(
                        () ->
                                controller.getImport(
                                        UUID.randomUUID().toString(),
                                        importId.toString(),
                                        request(uploaderId, Account.Role.collector)))
                .isInstanceOfSatisfying(
                        ApiFailure.class,
                        failure ->
                                assertThat(
                                                failure.response(context(uploaderId))
                                                        .getStatusCode()
                                                        .value())
                                        .isEqualTo(404));
        assertThatThrownBy(
                        () ->
                                controller.getImport(
                                        sourceId.toString(),
                                        importId.toString(),
                                        request(UUID.randomUUID(), Account.Role.collector)))
                .isInstanceOfSatisfying(
                        ApiFailure.class,
                        failure ->
                                assertThat(
                                                failure.response(context(uploaderId))
                                                        .getStatusCode()
                                                        .value())
                                        .isEqualTo(403));
        assertThat(
                        controller.getImport(
                                sourceId.toString(),
                                importId.toString(),
                                request(UUID.randomUUID(), Account.Role.admin)))
                .containsEntry("import_id", importId);
    }

    @Test
    void invalidFileAndStorageFailureDoNotExposeDetails() throws Exception {
        assertThatThrownBy(
                        () ->
                                controller.importFile(
                                        sourceId.toString(),
                                        new MockMultipartFile(
                                                "file",
                                                "works.pdf",
                                                "application/pdf",
                                                new byte[] {1}),
                                        request(uploaderId, Account.Role.collector)))
                .isInstanceOfSatisfying(
                        ApiFailure.class,
                        failure ->
                                assertThat(
                                                failure.response(context(uploaderId))
                                                        .getStatusCode()
                                                        .value())
                                        .isEqualTo(415));
        verifyNoInteractions(receipts);

        when(imports.save(any(), eq(sourceId), eq(uploaderId), any(), anyLong(), any()))
                .thenThrow(new IOException("secret storage path"));
        when(receipts.execute(any(), any(), any(), any(), any()))
                .thenAnswer(
                        call -> {
                            @SuppressWarnings("unchecked")
                            Function<String, WriteReceipts.Result> action = call.getArgument(4);
                            return new WriteReceipts.Outcome(
                                    UUID.randomUUID(), action.apply("request"), false);
                        });
        assertThatThrownBy(
                        () ->
                                controller.importFile(
                                        sourceId.toString(),
                                        new MockMultipartFile(
                                                "file",
                                                "works.csv",
                                                "text/csv",
                                                "id,title\n1,x".getBytes()),
                                        request(uploaderId, Account.Role.collector)))
                .isInstanceOfSatisfying(
                        ApiFailure.class,
                        failure -> {
                            assertThat(
                                            failure.response(context(uploaderId))
                                                    .getStatusCode()
                                                    .value())
                                    .isEqualTo(503);
                            assertThat(failure.getMessage()).doesNotContain("secret");
                        });
    }

    private static RequestContext context(UUID accountId) {
        return new RequestContext(
                UUID.randomUUID(), "1.0", Optional.of(new Operator.Human(accountId)));
    }

    private static MockHttpServletRequest request(UUID accountId, Account.Role role) {
        var request = new MockHttpServletRequest();
        var account = new Account(accountId, "collector", "Collector", Set.of(role), true, 1);
        request.setAttribute(
                AuthenticatedSession.class.getName(),
                new AuthenticatedSession(
                        UUID.randomUUID(), account, Instant.now().plusSeconds(60), null));
        request.setAttribute(RequestContext.class.getName(), context(accountId));
        request.addHeader("Idempotency-Key", UUID.randomUUID().toString());
        return request;
    }
}
