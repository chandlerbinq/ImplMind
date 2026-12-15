package com.implmind.server.security.service;

import com.implmind.server.security.SecurityProperties;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

/**
 * access token：HS256 的 JWT，只含 sub（用户 id）、jti、iat、exp，不含角色（ADR 0009）。
 *
 * <p>时间戳校验不留时钟偏差：签发和验证是同一个服务，没有偏差要容忍；默认的 60 秒会让刚过期的 token 继续可用。
 */
@Component
public class JwtService {

  private final JwtEncoder encoder;
  private final JwtDecoder decoder;
  private final Duration accessTtl;
  private final Clock clock;

  public JwtService(SecurityProperties props, Clock clock) {
    SecretKey key =
        new SecretKeySpec(props.jwtSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    this.encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
    NimbusJwtDecoder nimbus =
        NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
    JwtTimestampValidator timestamps = new JwtTimestampValidator(Duration.ZERO);
    timestamps.setClock(clock);
    nimbus.setJwtValidator(new DelegatingOAuth2TokenValidator<>(List.of(timestamps)));
    this.decoder = nimbus;
    this.accessTtl = Duration.ofMinutes(props.accessTtlMinutes());
    this.clock = clock;
  }

  public AccessToken issueAccessToken(long userId) {
    Instant now = clock.instant();
    JwtClaimsSet claims =
        JwtClaimsSet.builder()
            .subject(Long.toString(userId))
            .id(UUID.randomUUID().toString())
            .issuedAt(now)
            .expiresAt(now.plus(accessTtl))
            .build();
    String token =
        encoder
            .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
            .getTokenValue();
    return new AccessToken(token, accessTtl.toSeconds());
  }

  public JwtDecoder decoder() {
    return decoder;
  }

  public record AccessToken(String value, long expiresInSeconds) {}
}
