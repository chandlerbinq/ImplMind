package com.implmind.server.kb.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.kb.dto.CreateKbRequest;
import com.implmind.server.kb.dto.KbView;
import com.implmind.server.kb.dto.UpdateKbRequest;
import com.implmind.server.kb.service.KbService;
import com.implmind.server.security.AuthUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 知识库。创建和删除仅 ADMIN（SecurityConfig 的 URL 规则，先于参数校验）；修改需要该库的 MANAGER（KbService 里判断）。 */
@RestController
@RequestMapping("/api/v1/kbs")
@Validated
public class KbController {

  private final KbService kbs;

  public KbController(KbService kbs) {
    this.kbs = kbs;
  }

  @GetMapping
  public ApiResponse<PageResponse<KbView>> list(
      @AuthenticationPrincipal AuthUser user,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(kbs.list(user, page, size));
  }

  @PostMapping
  public ApiResponse<KbView> create(
      @AuthenticationPrincipal AuthUser user, @Valid @RequestBody CreateKbRequest request) {
    return ApiResponse.ok(kbs.create(user, request));
  }

  @PutMapping("/{id}")
  public ApiResponse<KbView> update(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long id,
      @Valid @RequestBody UpdateKbRequest request) {
    return ApiResponse.ok(kbs.update(user, id, request));
  }

  @DeleteMapping("/{id}")
  public ApiResponse<Void> delete(@PathVariable long id) {
    kbs.delete(id);
    return ApiResponse.ok();
  }
}
