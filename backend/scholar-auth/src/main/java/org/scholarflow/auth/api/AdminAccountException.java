package org.scholarflow.auth.api;

/** 后台账号管理业务异常。 */
public final class AdminAccountException extends RuntimeException {
    public enum Kind {
        INVALID_INPUT,
        FORBIDDEN,
        NOT_FOUND,
        CONFLICT
    }

    private final Kind kind;

    public AdminAccountException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
