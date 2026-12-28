package org.scholarflow.collection.config;

import java.util.Optional;
import org.scholarflow.collection.api.BatchCommits;
import org.scholarflow.collection.api.CollectionRunner;
import org.scholarflow.collection.api.SourceHttpClient;
import org.scholarflow.collection.api.TaskIndexSync;
import org.scholarflow.collection.infrastructure.CrossrefReader;
import org.scholarflow.collection.infrastructure.OpenAlexReader;
import org.scholarflow.collection.infrastructure.ScheduledCollectionRunner;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.processing.api.RecordCleaner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
public class RunnerConfiguration {
    @Bean
    CollectionRunner collectionRunner(
            JdbcClient jdbc,
            SourceHttpClient httpClient,
            BatchCommits commits,
            ObjectStorage sourceStorage,
            RecordCleaner cleaner,
            OpenAlexReader openAlex,
            CrossrefReader crossref,
            Optional<TaskIndexSync> indexSync,
            @Value("${scholarflow.collection.openalex-api-key:}") String openAlexApiKey) {
        return new ScheduledCollectionRunner(
                jdbc,
                httpClient,
                commits,
                sourceStorage,
                cleaner,
                openAlex,
                crossref,
                indexSync.orElseGet(TaskIndexSync::noop),
                openAlexApiKey);
    }
}
