package com.implmind.server.document;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 文档上传、入库任务投递相关的配置，以及补偿投递的定时调度。 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties({UploadProperties.class, IngestProperties.class})
public class DocumentConfig {}
