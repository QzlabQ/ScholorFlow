package org.scholarflow.search.api;

public enum IndexKind {
    ACHIEVEMENT("sf-achievement"),
    SCHOLAR("sf-scholar"),
    INSTITUTION("sf-institution");

    private final String alias;

    IndexKind(String alias) {
        this.alias = alias;
    }

    public String alias() {
        return alias;
    }

    public String idField() {
        return name().toLowerCase(java.util.Locale.ROOT) + "_id";
    }
}
