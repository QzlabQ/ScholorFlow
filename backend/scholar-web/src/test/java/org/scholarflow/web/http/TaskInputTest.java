package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class TaskInputTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void rejectsInvalidScopes() {
        for (String scope :
                new String[] {
                    "{}",
                    "{\"year_from\":2025,\"year_to\":2020}",
                    "{\"year_from\":1800.5}",
                    "{\"record_ids\":[\"a\",\"a\"]}",
                    "{\"institution_ids\":[\"bad\"]}",
                    "{\"year_to\":2020,\"cursor\":\"secret\"}",
                    "{\"updated_since\":\"2020-01-01T00:00:00Z\"}"
                }) {
            var body =
                    mapper.readTree(
"""
{"name":"test","source_id":"00000000-0000-4000-8000-000000000001","config_version":"1","mode":"full","scope":%s}
"""
                                    .formatted(scope));
            assertThatThrownBy(() -> TaskInput.parse(body)).isInstanceOf(ApiFailure.class);
        }
    }

    @Test
    void versionMustBeOnePositiveInteger() {
        for (String body :
                new String[] {
                    "{}",
                    "{\"expected_version\":0}",
                    "{\"expected_version\":\"1\"}",
                    "{\"expected_version\":1,\"extra\":true}"
                })
            assertThatThrownBy(() -> TaskInput.version(mapper.readTree(body)))
                    .isInstanceOf(ApiFailure.class);
    }
}
