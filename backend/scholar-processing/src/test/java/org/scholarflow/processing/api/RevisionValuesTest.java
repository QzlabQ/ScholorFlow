package org.scholarflow.processing.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class RevisionValuesTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void preservesTheDraftAndNormalizesOnlyTheFormalValues() {
        var changes =
                mapper.readTree(
                        """
            [{"property":"title","new_value":"Ａ   Book"},
             {"property":"year","new_value":null},
             {"property":"doi","new_value":"https://doi.org/10.1234/EXAMPLE"},
             {"property":"visibility","new_value":"private"}]
            """);
        var values = RevisionValues.validate("achievement", changes);
        assertThat(values)
                .containsEntry("title_normalized", "a book")
                .containsEntry("doi", "10.1234/example")
                .containsEntry("year", null)
                .containsEntry("visibility", "private");
        assertThat(changes.get(2).path("new_value").asString())
                .isEqualTo("https://doi.org/10.1234/EXAMPLE");
    }

    @Test
    void rejectsPropertiesForAnotherTargetDuplicateKeysAndMalformedValues() {
        for (String invalid :
                new String[] {
                    "[{\"property\":\"owner_id\",\"new_value\":null}]",
                    "[{\"property\":\"year\",\"new_value\":\"1799\"}]",
                    "[{\"property\":\"year\",\"new_value\":\"20x0\"}]",
                    "[{\"property\":\"title\",\"new_value\":null}]",
                    "[{\"property\":\"visibility\",\"new_value\":\"approved\"}]",
                    "[{\"property\":\"doi\",\"new_value\":\"example.org\"}]",
                    "[{\"property\":\"year\",\"new_value\":null},{\"property\":\"year\",\"new_value\":\"2024\"}]"
                }) {
            assertThatThrownBy(
                            () -> RevisionValues.validate("achievement", mapper.readTree(invalid)))
                    .isInstanceOf(RevisionValues.Invalid.class);
        }
    }

    @Test
    void bylineCanBeUnlinkedButMustUseACompleteInstitutionIdentifier() {
        var changes = mapper.createArrayNode();
        changes.addObject().put("property", "scholar_id").putNull("new_value");
        var org = changes.addObject().put("property", "institution_id");
        for (String invalid : new String[] {"1-2-3-4-5", "bad-id"}) {
            org.put("new_value", invalid);
            assertThatThrownBy(() -> RevisionValues.validate("contribution", changes))
                    .isInstanceOf(RevisionValues.Invalid.class);
        }
        String id = UUID.randomUUID().toString();
        org.put("new_value", id);
        assertThat(RevisionValues.validate("contribution", changes))
                .containsEntry("institution_id", id)
                .containsEntry("scholar_id", null);
    }
}
