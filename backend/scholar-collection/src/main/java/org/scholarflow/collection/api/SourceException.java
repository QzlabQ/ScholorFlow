package org.scholarflow.collection.api;

/** 来源登记或配置变更时的业务错误。 */
public final class SourceException extends RuntimeException {
    public enum Kind {
        INVALID_INPUT,
        PAYLOAD_TOO_LARGE,
        UNSUPPORTED_MEDIA_TYPE,
        NOT_FOUND,
        CONFLICT
    }

    private final Kind kind;

    public SourceException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
