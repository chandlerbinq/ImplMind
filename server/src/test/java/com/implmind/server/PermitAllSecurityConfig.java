package com.implmind.server;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;

/**
 * 只测 Web 层行为（统一响应、异常处理、traceId）的切片测试用：放行所有请求。认证本身由 AuthIntegrationTest 覆盖， 否则 Spring Boot
 * 默认的安全配置会让所有请求先返回 401。
 */
@TestConfiguration
public class PermitAllSecurityConfig {

  @Bean
  SecurityFilterChain permitAll(HttpSecurity http) throws Exception {
    return http.csrf(AbstractHttpConfigurer::disable)
        .authorizeHttpRequests(a -> a.anyRequest().permitAll())
        .build();
  }
}
