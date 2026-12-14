package com.implmind.server.security.dto;

/**
 * @param expiresIn access token 的有效秒数
 */
public record TokenResponse(String accessToken, String refreshToken, long expiresIn) {

  @Override
  public String toString() {
    return "TokenResponse{expiresIn=" + expiresIn + "}";
  }
}
