package org.scholarflow.collection.config;

import org.scholarflow.processing.config.WorkConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 仅由采集进程装配批次写入能力。 */
@Configuration(proxyBeanMethods = false)
@Import(WorkConfiguration.class)
public class BatchConfiguration {}
