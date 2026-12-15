package com.implmind.server.chat;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 问答相关的配置。 */
@Configuration
@EnableConfigurationProperties({ChatProperties.class, AiProperties.class})
public class ChatConfig {}
