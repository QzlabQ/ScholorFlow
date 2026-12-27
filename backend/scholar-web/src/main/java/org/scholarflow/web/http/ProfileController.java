package org.scholarflow.web.http;

import com.fasterxml.jackson.annotation.JsonSetter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.validator.constraints.CodePointLength;
import org.scholarflow.auth.api.AccountProfiles;
import org.scholarflow.auth.api.AccountProfiles.Field;
import org.scholarflow.auth.api.AccountProfiles.Profile;
import org.scholarflow.common.api.ApplicationError.Code;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.web.application.ProfileWrites;
import org.scholarflow.web.security.LoginAttempts;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/accounts/me")
public class ProfileController {
    private final AccountProfiles profiles;
    private final ProfileWrites writes;

    public ProfileController(AccountProfiles profiles, ProfileWrites writes) {
        this.profiles = profiles;
        this.writes = writes;
    }

    @GetMapping
    Map<String, Object> getProfile(HttpServletRequest request) {
        return response(profiles.getProfile(SessionController.requireSession(request)));
    }

    @PatchMapping
    Map<String, Object> updateProfile(
            @RequestBody @Valid EditProfile input,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request) {
        if (input.changes.isEmpty()) throw new ApiFailure(Code.INVALID_INPUT, "请提供要修改的个人资料");
        return response(
                writes.updateProfile(call(request, key, input.expectedVersion), input.changes));
    }

    @PutMapping("/password")
    Map<String, Object> changePassword(
            @RequestBody @Valid ChangePassword input,
            @RequestHeader("Idempotency-Key") UUID key,
            HttpServletRequest request,
            HttpServletResponse response) {
        var call = call(request, key, input.expectedVersion());
        if (input.newPassword().equals(input.currentPassword()))
            throw new ApiFailure(Code.INVALID_INPUT, "新密码不能与原密码相同");
        long version;
        try {
            version = writes.changePassword(call, input.currentPassword(), input.newPassword());
        } catch (LoginAttempts.Limited limited) {
            throw ApiFailure.rateLimited(limited.seconds());
        }
        SessionController.clearSession(response);
        return Map.of("account_id", call.session().account().id(), "version", version);
    }

    private static ProfileWrites.Call call(HttpServletRequest request, UUID key, long version) {
        return new ProfileWrites.Call(
                SessionController.requireSession(request),
                (RequestContext) request.getAttribute(RequestContext.class.getName()),
                key,
                version);
    }

    private static Map<String, Object> response(Profile profile) {
        var account = profile.account();
        var result = new LinkedHashMap<String, Object>();
        result.put("account_id", account.id());
        result.put("login_name", account.loginName());
        result.put("roles", account.roles().stream().map(Enum::name).sorted().toList());
        result.put("display_name", account.displayName());
        result.put("enabled", account.enabled());
        result.put("version", account.version());
        if (profile.email() != null) result.put("email", profile.email());
        if (profile.institutionName() != null)
            result.put("institution_name", profile.institutionName());
        if (profile.managedPortalId() != null)
            result.put("managed_portal_id", profile.managedPortalId());
        return Map.of("account", result);
    }

    record ChangePassword(
            @NotNull @Positive Long expectedVersion,
            @NotNull @CodePointLength(min = 1, max = 1024) String currentPassword,
            @NotNull @CodePointLength(min = 12, max = 128) String newPassword) {
        @Override
        public String toString() {
            return "ChangePassword[redacted]";
        }
    }

    static final class EditProfile {
        private static final String TEXT = "(?sU)(?=.*\\S)[^\\x00]+";
        private final Map<Field, String> changes = new EnumMap<>(Field.class);

        @NotNull @Positive @JsonSetter Long expectedVersion;

        @JsonSetter
        public void setDisplayName(String value) {
            changes.put(Field.display_name, value);
        }

        @JsonSetter
        public void setEmail(String value) {
            changes.put(Field.email, value);
        }

        @JsonSetter
        public void setInstitutionName(String value) {
            changes.put(Field.institution_name, value);
        }

        @Pattern(regexp = TEXT)
        @CodePointLength(max = 80)
        public String getDisplayName() {
            return changes.get(Field.display_name);
        }

        @Email
        @Pattern(regexp = "[^\\x00]+")
        @CodePointLength(min = 1, max = 254)
        public String getEmail() {
            return changes.get(Field.email);
        }

        @Pattern(regexp = TEXT)
        @CodePointLength(max = 200)
        public String getInstitutionName() {
            return changes.get(Field.institution_name);
        }
    }
}
