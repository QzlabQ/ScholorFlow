package org.scholarflow.collection.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.scholarflow.collection.api.SourceDraft;
import org.scholarflow.collection.api.SourceException;
import org.scholarflow.collection.api.SourceException.Kind;

class SourceRulesTest {
    private static final Instant VERIFIED = Instant.parse("2026-12-26T00:00:00Z");

    @Test
    void acceptsApprovedHttpsAndFileImportDescriptions() {
        var api =
                SourceRules.validate(
                        new SourceDraft(
                                "  D01 OpenAlex  ",
                                "https://api.openalex.org/works?mailto=team@example.org",
                                "CC0 书目元数据，排除全文",
                                true,
                                1000,
                                VERIFIED));
        assertThat(api.sourceName()).isEqualTo("D01 OpenAlex");
        assertThat(api.endpoint())
                .isEqualTo("https://api.openalex.org/works?mailto=team@example.org");
        assertThat(api.verifiedAt()).isEqualTo(VERIFIED);

        var file =
                SourceRules.validate(
                        new SourceDraft(
                                "D02 DBLP",
                                "文件导入，快照 DOI 10.4230/dblp.xml.2024-11-04 转换为 CSV 或 JSON Lines",
                                "仅该快照的 CC0 书目元数据，需要 API Key 时由后台注入",
                                false,
                                1500,
                                null));
        assertThat(file.enabled()).isFalse();
        assertThat(file.verifiedAt()).isNull();

        var enabledFile =
                SourceRules.validate(
                        new SourceDraft(
                                "D02 DBLP",
                                "文件导入，快照 DOI 10.4230/dblp.xml.2024-11-04 转换为 CSV 或 JSON Lines",
                                "仅核实该快照的 CC0 书目元数据",
                                true,
                                1000,
                                VERIFIED));
        assertThat(enabledFile.enabled()).isTrue();
        assertThat(enabledFile.verifiedAt()).isEqualTo(VERIFIED);

        var manualDisabled =
                SourceRules.validate(
                        new SourceDraft(
                                "D04 ORCID 公开档案",
                                "人工核验申请人提供的 ORCID iD",
                                "仅审核人按申请查看 Everyone 公开资料，停用采集。",
                                false,
                                1000,
                                null));
        assertThat(manualDisabled.enabled()).isFalse();
    }

    @Test
    void rejectsUnsafeEndpointsAndInvalidPolicies() {
        for (String badEndpoint :
                List.of(
                        "",
                        "   ",
                        "http://api.example.com/works",
                        "ftp://api.example.com/dump",
                        "file:///etc/passwd",
                        "https://user:pass@api.example.com/works",
                        "https://api.example.com/works#section",
                        "https://api.example.com/works?api_key=abc123",
                        "https://api.example.com/works?TOKEN=xyz",
                        "https://api.example.com/works?access%5Ftoken=xyz",
                        "https://api.example.com/works?key=secret",
                        "https://",
                        "https:/api.example.org/works",
                        "https:api.example.org/works",
                        "http:/api.example.org/works",
                        "https://api.example.com/a\nb",
                        "文件导入 https://api.example.com/works?api_key=abc",
                        "文件导入 https:/api.example.org/works",
                        "文件导入 api_key=abc123",
                        "接口说明 password: secret")) {
            assertInvalid(
                    new SourceDraft("Test", badEndpoint, "CC0", false, 1000, null), badEndpoint);
        }

        for (String badEnabledEndpoint :
                List.of(
                        "人工核验申请人提供的 ORCID iD",
                        "人工核验申请人提供的机构主页",
                        "文件导入，人工核验申请人提供的 ORCID iD",
                        "人工查阅公开主页",
                        "Manual verification only",
                        "待定",
                        "文件导入",
                        "文件导入，   ",
                        "https:/api.example.org/works")) {
            assertInvalid(
                    new SourceDraft("Test", badEnabledEndpoint, "CC0", true, 1000, VERIFIED),
                    "enabled: " + badEnabledEndpoint);
        }

        // 即使把入口换成 HTTPS，D04/D08 或许可限定为人工核验的来源仍不得启用
        assertInvalid(
                new SourceDraft(
                        "D04 ORCID 公开档案",
                        "https://orcid.org/",
                        "仅审核人按申请查看 Everyone 公开资料，核实本人关系。停用采集。",
                        true,
                        1000,
                        VERIFIED),
                "D04 switched to https");
        assertInvalid(
                new SourceDraft(
                        "D08 高校与科研机构公开主页",
                        "https://faculty.example.org/",
                        "停用，缺少具体网址和站点条款。仅在核准后由审核人查阅公开任职和方向，排除联系方式。",
                        true,
                        1000,
                        VERIFIED),
                "D08 switched to https");
        assertInvalid(
                new SourceDraft("D04", "https://orcid.org/", "公开", true, 1000, VERIFIED),
                "D04 code only");
        assertInvalid(
                new SourceDraft("Custom", "https://example.org/", "仅审核人核验", true, 1000, VERIFIED),
                "manual license note");
        assertThat(SourceRules.isManualVerification("D040 测试", "https://example.org/", "CC0 书目元数据"))
                .isFalse();

        assertInvalid(
                new SourceDraft(null, "https://example.org", "CC0", false, 1000, null),
                "null name");
        assertInvalid(
                new SourceDraft(" ", "https://example.org", "CC0", false, 1000, null),
                "blank name");
        assertInvalid(
                new SourceDraft("a".repeat(201), "https://example.org", "CC0", false, 1000, null),
                "long name");
        assertInvalid(
                new SourceDraft("D01", "https://example.org", "   ", false, 1000, null),
                "blank license");
        assertInvalid(
                new SourceDraft("D01", "https://example.org", "a".repeat(2001), false, 1000, null),
                "long license");
        assertInvalid(
                new SourceDraft("D01", "https://example.org", "CC0", false, 999, null),
                "interval below 1000");
        assertInvalid(
                new SourceDraft("D01", "https://example.org", "CC0", true, 1000, null),
                "enabled without verified_at");
        assertInvalid(null, "null draft");
    }

    @Test
    void checksUnicodeCodePointLengthAndNextVersion() {
        String emojiName = "😀".repeat(200);
        assertThat(
                        SourceRules.validate(
                                        new SourceDraft(
                                                emojiName,
                                                "https://example.org/works",
                                                "CC0",
                                                false,
                                                1000,
                                                null))
                                .sourceName())
                .isEqualTo(emojiName);
        assertInvalid(
                new SourceDraft(
                        "😀".repeat(201), "https://example.org/works", "CC0", false, 1000, null),
                "201 code points");

        assertThat(SourceRules.nextVersion("1")).isEqualTo("2");
        assertThat(SourceRules.nextVersion("99")).isEqualTo("100");
        assertThat(SourceRules.nextVersion("legacy-v1")).startsWith("v-");
        assertThatThrownBy(() -> SourceRules.requireVersion(" "))
                .isInstanceOf(SourceException.class);
    }

    @Test
    void redactsCredentialsFromLegacyEndpoints() {
        assertThat(
                        SourceRules.redactEndpoint(
                                "https://alice:hunter2@api.example.com/v1?page=1&api_key=realSecret&token=t"))
                .isEqualTo("https://api.example.com/v1?page=1&api_key=***&token=***");
        assertThat(SourceRules.redactEndpoint("导入说明 https://u:p@example.com?secret=xyz"))
                .isEqualTo("导入说明 https://example.com?secret=***");
        assertThat(SourceRules.redactEndpoint("说明 token=abcd1234")).isEqualTo("说明 token=***");
        assertThat(SourceRules.redactEndpoint(null)).isNull();
    }

    private static void assertInvalid(SourceDraft draft, String label) {
        assertThatThrownBy(() -> SourceRules.validate(draft))
                .as(label)
                .isInstanceOfSatisfying(
                        SourceException.class,
                        error -> assertThat(error.kind()).isEqualTo(Kind.INVALID_INPUT));
    }
}
