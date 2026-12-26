package org.scholarflow.web.config;

import org.scholarflow.auth.config.AccountConfiguration;
import org.scholarflow.web.security.CsrfTokens;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(AccountConfiguration.class)
class AuthenticationConfiguration {
    @Bean
    CsrfTokens csrfTokens(@Value("${scholarflow.request-hmac-key}") String key) {
        return new CsrfTokens(key);
    }
}
