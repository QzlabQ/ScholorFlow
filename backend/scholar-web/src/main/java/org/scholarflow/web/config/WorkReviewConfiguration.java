package org.scholarflow.web.config;

import org.scholarflow.processing.config.ReviewConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(ReviewConfiguration.class)
class WorkReviewConfiguration {}
