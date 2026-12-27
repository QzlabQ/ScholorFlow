package org.scholarflow.search.api;

import tools.jackson.databind.JsonNode;

/** 仅接收服务端生成的候选查询，返回值仍须在正式库复核。 */
public interface SearchReader {
    boolean available();

    JsonNode search(IndexKind kind, JsonNode query);
}
