package org.scholarflow.web.http;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.Locale;
import org.hibernate.validator.constraints.CodePointLength;
import org.scholarflow.auth.api.ResearcherProfile;
import org.scholarflow.web.application.RequestFingerprint;
import tools.jackson.databind.node.JsonNodeFactory;

/** 仅接收公开注册允许填写的资料。可选项允许省略，显式 null 不符合接口定义。 */
final class Registration {
    private static final String TEXT = "(?sU)(?=.*\\S)[^\\x00]+";

    @NotNull
    @Pattern(regexp = "[A-Za-z0-9_]{4,32}")
    String loginName;

    @JsonSetter(nulls = Nulls.FAIL)
    @NotNull
    @CodePointLength(min = 12, max = 128)
    String password;

    @JsonSetter(nulls = Nulls.FAIL)
    @Pattern(regexp = TEXT)
    @CodePointLength(max = 80)
    String displayName;

    @JsonSetter(nulls = Nulls.FAIL)
    @Email
    @CodePointLength(min = 1, max = 254)
    @Pattern(regexp = "[^\\x00]+")
    String email;

    @JsonSetter(nulls = Nulls.FAIL)
    @Pattern(regexp = TEXT)
    @CodePointLength(max = 200)
    String institutionName;

    @JsonSetter(nulls = Nulls.FAIL)
    boolean rememberMe;

    @JsonSetter(nulls = Nulls.FAIL)
    public void setLoginName(String value) {
        loginName = value.strip();
    }

    ResearcherProfile profile() {
        return new ResearcherProfile(displayName, email, institutionName);
    }

    RequestFingerprint.Content fingerprint(RequestFingerprint fingerprints) {
        return fingerprints.json(
                JsonNodeFactory.instance
                        .objectNode()
                        .put("login_name", loginName.toLowerCase(Locale.ROOT))
                        .put("password", password)
                        .put("display_name", displayName)
                        .put("email", email)
                        .put("institution_name", institutionName)
                        .put("remember_me", rememberMe));
    }
}
