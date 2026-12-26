package org.scholarflow.auth.api;

import java.util.Optional;
import java.util.UUID;

/** 网站使用的会话入口，不暴露数据库凭据或持久化对象。 */
public interface Sessions {
    SessionGrant register(
            String loginName, String password, ResearcherProfile profile, boolean rememberMe);

    SessionGrant login(String loginName, String password, boolean rememberMe);

    Optional<AuthenticatedSession> resolve(String rawToken);

    void logout(String rawToken);

    void logoutAll(UUID accountId);
}
