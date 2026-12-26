package org.scholarflow.auth.api;

/** 登录失败和无效会话共用固定的公开错误。 */
public final class UnauthenticatedException extends RuntimeException {
    public UnauthenticatedException() {
        super("需要登录或登录信息无效");
    }
}
