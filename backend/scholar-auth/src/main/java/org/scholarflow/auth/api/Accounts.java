package org.scholarflow.auth.api;

import java.util.Optional;
import java.util.UUID;

/** 内部认证入口，HTTP 层仍须检查会话、防伪、限流与操作权限。 */
public interface Accounts {
    Optional<Account> findById(UUID id);

    Optional<Account> findByLoginName(String loginName);

    boolean isLoginNameTaken(String loginName);

    /** 保存科研人员账号与凭据，可参与调用方的注册事务。 */
    default Account createResearcher(String loginName, String password) {
        return createResearcher(loginName, password, new ResearcherProfile(null, null, null));
    }

    Account createResearcher(String loginName, String password, ResearcherProfile profile);

    /** 不存在、停用及密码错误均返回空结果。 */
    Optional<Account> verify(String loginName, String password);
}
