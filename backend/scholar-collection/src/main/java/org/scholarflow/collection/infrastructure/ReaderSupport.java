package org.scholarflow.collection.infrastructure;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.scholarflow.processing.api.NormalizedRecord;
import org.scholarflow.processing.api.RawRecord;
import tools.jackson.databind.JsonNode;

final class ReaderSupport {
    private ReaderSupport() {}

    static String text(JsonNode node, String field) {
        var value = node.path(field);
        return value.isTextual() ? value.textValue().strip() : "";
    }

    static String firstText(JsonNode node, String field) {
        var value = node.path(field);
        if (value.isArray() && !value.isEmpty())
            return value.get(0).isTextual() ? value.get(0).textValue().strip() : "";
        return text(value, "");
    }

    static UUID id(String source, String key) {
        return UUID.nameUUIDFromBytes((source + "\0" + key).getBytes(StandardCharsets.UTF_8));
    }

    static String year(JsonNode node, String field) {
        var value = node.path(field);
        if (value.isInt() || value.isLong()) return value.asText();
        return "";
    }

    static RawRecord.Identifier sourceIdentifier(String value) {
        return new RawRecord.Identifier(
                NormalizedRecord.IdentifierKind.SOURCE_RECORD, "source", value);
    }

    static RawRecord.Identifier doi(String value) {
        return new RawRecord.Identifier(NormalizedRecord.IdentifierKind.DOI, "doi", value);
    }
}
