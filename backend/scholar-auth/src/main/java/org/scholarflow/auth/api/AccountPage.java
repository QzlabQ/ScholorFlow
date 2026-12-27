package org.scholarflow.auth.api;

import java.util.List;

/** 后台账号分页结果。 */
public record AccountPage(List<AccountDetails> items, int page, int pageSize, long total) {
    public AccountPage {
        items = List.copyOf(items);
    }
}
