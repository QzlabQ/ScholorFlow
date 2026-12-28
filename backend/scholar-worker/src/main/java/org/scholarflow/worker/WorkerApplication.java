package org.scholarflow.worker;

import java.util.List;
import org.scholarflow.search.api.IndexSync;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
public class WorkerApplication {
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @Profile("!index-rebuild")
    static class Scheduling {}

    public static void main(String[] args) {
        var app = new SpringApplication(WorkerApplication.class);
        if (!List.of(args).contains("--rebuild-index")) {
            app.run(args);
            return;
        }
        // 一次性维护进程不调度采集、同步或通知任务。
        app.setAdditionalProfiles("index-rebuild");
        try (var context = app.run(args)) {
            context.getBean(IndexSync.class).rebuild();
        }
    }
}
