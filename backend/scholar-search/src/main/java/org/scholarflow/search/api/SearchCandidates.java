package org.scholarflow.search.api;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 检索服务内部的有序候选，尚未通过正式库复核，不能直接作为公开响应。 */
public record SearchCandidates(
        List<Hit> hits, Set<String> indices, int utcYear, String rankingVersion) {
    public SearchCandidates {
        hits = List.copyOf(hits);
        indices = Set.copyOf(indices);
    }

    public record Hit(
            UUID id, long recordVersion, Integer year, double bm25, boolean exact, double rank) {}
}
