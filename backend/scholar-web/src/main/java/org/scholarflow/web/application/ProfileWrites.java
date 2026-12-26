package org.scholarflow.web.application;

import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.scholarflow.auth.api.AccountProfiles;
import org.scholarflow.auth.api.AccountProfiles.Field;
import org.scholarflow.auth.api.AccountProfiles.Profile;
import org.scholarflow.auth.api.AuthenticatedSession;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.web.application.WriteReceipts.Request;
import org.scholarflow.web.application.WriteReceipts.Result;
import org.scholarflow.web.security.LoginAttempts;
import org.springframework.stereotype.Service;
import tools.jackson.databind.node.JsonNodeFactory;

@Service
public final class ProfileWrites {
    public record Call(
            AuthenticatedSession session, RequestContext context, UUID key, long version) {}

    private final AccountProfiles profiles;
    private final WriteReceipts receipts;
    private final RequestFingerprint fingerprints;
    private final ProfileResults results;
    private final AuditTrail audit;
    private final LoginAttempts passwordAttempts;

    ProfileWrites(
            AccountProfiles profiles,
            WriteReceipts receipts,
            RequestFingerprint fingerprints,
            ProfileResults results,
            AuditTrail audit,
            Clock clock) {
        this.profiles = profiles;
        this.receipts = receipts;
        this.fingerprints = fingerprints;
        this.results = results;
        this.audit = audit;
        this.passwordAttempts = new LoginAttempts(clock);
    }

    public Profile updateProfile(Call call, Map<Field, String> changes) {
        var request =
                new Request(
                        call.context().requestId(),
                        call.key(),
                        "updateProfile",
                        "PATCH",
                        "/api/v1/accounts/me",
                        call.version());
        var body = JsonNodeFactory.instance.objectNode().put("expected_version", call.version());
        changes.forEach((field, value) -> body.put(field.name(), value));
        var outcome =
                receipts.execute(
                        request,
                        fingerprints.json(body),
                        () -> authorize(call),
                        () -> profiles.lockVersion(call.session()),
                        ignored -> {
                            Profile profile = profiles.updateProfile(call.session(), changes);
                            recordChange(call, request.operation(), profile.account().version());
                            return new Result(200, results.save(profile, call.key()));
                        });
        return results.read(
                call.session().account().id(), call.key(), outcome.result().reference());
    }

    public long changePassword(Call call, String current, String replacement) {
        var request =
                new Request(
                        call.context().requestId(),
                        call.key(),
                        "changePassword",
                        "PUT",
                        "/api/v1/accounts/me/password",
                        call.version());
        var body =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("expected_version", call.version())
                        .put("current_password", current)
                        .put("new_password", replacement);
        var content = fingerprints.json(body);
        var account = profiles.getProfile(call.session()).account();
        var stored = receipts.completed(new WriteReceipts.Account(account.id()), request, content);
        if (stored.isPresent()) return Long.parseLong(stored.get().reference());
        if (account.version() != call.version())
            throw new WriteReceipts.Conflict("对象版本已变化，请重新读取后提交");

        var prepared =
                passwordAttempts.verify(
                        account.id().toString(),
                        () -> profiles.preparePassword(call.session(), current, replacement));
        var outcome =
                receipts.execute(
                        request,
                        content,
                        () -> authorize(call),
                        () -> profiles.lockVersion(call.session()),
                        ignored -> {
                            long version = profiles.changePassword(call.session(), prepared);
                            recordChange(call, request.operation(), version);
                            return new Result(200, Long.toString(version));
                        });
        return Long.parseLong(outcome.result().reference());
    }

    private WriteReceipts.Account authorize(Call call) {
        var profile = profiles.getProfile(call.session());
        return new WriteReceipts.Account(profile.account().id());
    }

    private void recordChange(Call call, String operation, long version) {
        audit.recordChange(
                new AuditTrail.Context(call.context(), "self_service", null, null, null),
                new AuditTrail.Action("user_account", call.session().account().id(), operation),
                new AuditTrail.Change(call.version(), version, Set.of()));
    }
}
