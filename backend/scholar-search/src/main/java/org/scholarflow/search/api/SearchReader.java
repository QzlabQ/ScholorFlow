package org.scholarflow.search.api;

import tools.jackson.databind.JsonNode;

/** 仅接收服务端生成的候选查询，返回值仍须在正式库复核。 */
public interface SearchReader {
    boolean available();

    /** 首次查询时读取全部候选。继续翻页须复用原快照。 */
    SearchCandidates candidates(SearchRequest request);

    JsonNode search(IndexKind kind, JsonNode query);
}
