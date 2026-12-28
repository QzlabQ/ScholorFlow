package org.scholarflow.web.config;

import org.scholarflow.collection.api.ImportFiles;
import org.scholarflow.collection.api.OriginalRecords;
import org.scholarflow.collection.infrastructure.JdbcImportFiles;
import org.scholarflow.collection.infrastructure.JdbcOriginalRecords;
import org.scholarflow.common.api.AuditTrail;
import org.scholarflow.common.api.ObjectStorage;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
class CollectionImportsConfiguration {
    @Bean
    ImportFiles importFiles(
            JdbcClient jdbc, @Qualifier("sourceStorage") ObjectStorage storage, AuditTrail audit) {
        return new JdbcImportFiles(jdbc, storage, audit);
    }

    @Bean
    OriginalRecords originalRecords(JdbcClient jdbc) {
        return new JdbcOriginalRecords(jdbc);
    }
}
