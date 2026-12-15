package com.implmind.server.security;

import com.implmind.server.security.service.JwtService;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/** 无状态的 Bearer token 认证（ADR 0009）。 */
@Configuration
@EnableMethodSecurity
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityConfig {

  /** 公开的 POST 接口：授权规则和"不解析令牌头"（PublicPathBearerTokenResolver）共用这几份清单，不会各写各的。 */
  private static final String[] PUBLIC_POSTS = {"/api/v1/auth/login", "/api/v1/auth/refresh"};

  private static final String[] PUBLIC_ANY = {"/actuator/health", "/actuator/health/**"};

  /** 接口文档（开启时）。界面入口 /api/docs 会重定向到 /api/swagger-ui/，静态资源在那里（ADR 0015）。 */
  private static final String[] API_DOCS = {"/api/docs", "/api/docs/**", "/api/swagger-ui/**"};

  @Bean
  SecurityFilterChain securityFilterChain(
      HttpSecurity http,
      JwtDecoder decoder,
      UserAuthenticationConverter converter,
      JsonAuthHandlers handlers,
      @Value("${springdoc.api-docs.enabled:true}") boolean apiDocsEnabled)
      throws Exception {
    http
        // 只用 Authorization 头，不用 Cookie，没有 CSRF 的攻击面
        .csrf(AbstractHttpConfigurer::disable)
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .formLogin(AbstractHttpConfigurer::disable)
        .httpBasic(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .authorizeHttpRequests(auth -> {
          if (apiDocsEnabled) {
            // 接口文档只描述接口，不含数据；接口本身照常要求 token（ADR 0015）。
            // 关闭时这些路径不放行，和任何未知路径一样得到 401
            auth.requestMatchers(API_DOCS).permitAll();
          }
          auth.requestMatchers(HttpMethod.POST, PUBLIC_POSTS)
              .permitAll()
              .requestMatchers(PUBLIC_ANY)
              .permitAll()
              // ADMIN 专用的接口集中列在这里：URL 规则在过滤器链里，先于参数解析和校验，
              // MEMBER 带着错误的请求体也得到 403，而不是 400
              // /** 也匹配 /api/v1/users 本身
              .requestMatchers("/api/v1/users/**")
              .hasRole("ADMIN")
              .requestMatchers(HttpMethod.POST, "/api/v1/kbs")
              .hasRole("ADMIN")
              .requestMatchers(HttpMethod.DELETE, "/api/v1/kbs/*")
              .hasRole("ADMIN")
              // 其余全部要登录，包括不存在的路径：未登录得到 401，不泄露路径是否存在
              .anyRequest()
              .authenticated();
        })
        .oauth2ResourceServer(oauth ->
            oauth
                .bearerTokenResolver(
                    new PublicPathBearerTokenResolver(publicRequests(apiDocsEnabled)))
                .jwt(jwt -> jwt.decoder(decoder).jwtAuthenticationConverter(converter::convert))
                .authenticationEntryPoint(handlers)
                .accessDeniedHandler(handlers))
        .exceptionHandling(e -> e.authenticationEntryPoint(handlers).accessDeniedHandler(handlers));
    return http.build();
  }

  /** 不需要令牌的请求，与上面的 permitAll 一致。 */
  private static RequestMatcher publicRequests(boolean apiDocsEnabled) {
    PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
    List<RequestMatcher> matchers = new ArrayList<>();
    for (String path : PUBLIC_POSTS) {
      matchers.add(paths.matcher(HttpMethod.POST, path));
    }
    for (String path : PUBLIC_ANY) {
      matchers.add(paths.matcher(path));
    }
    if (apiDocsEnabled) {
      for (String path : API_DOCS) {
        matchers.add(paths.matcher(path));
      }
    }
    return new OrRequestMatcher(matchers);
  }

  @Bean
  JwtDecoder jwtDecoder(JwtService jwtService) {
    // 同时让 Spring Boot 不再生成默认的用户和随机密码
    return jwtService.decoder();
  }

  @Bean
  PasswordEncoder passwordEncoder() {
    return new BCryptPasswordEncoder();
  }

  @Bean
  @ConditionalOnMissingBean
  Clock clock() {
    return Clock.systemUTC();
  }
}
