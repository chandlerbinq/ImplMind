package com.implmind.server.kb.controller;

import com.implmind.server.common.response.ApiResponse;
import com.implmind.server.common.response.PageResponse;
import com.implmind.server.kb.dto.MemberView;
import com.implmind.server.kb.dto.SetMemberRequest;
import com.implmind.server.kb.service.KbMemberService;
import com.implmind.server.security.AuthUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 知识库成员，需要该库的 MANAGER（ADMIN 也算），判断在 KbMemberService 里。 */
@Tag(name = "知识库成员", description = "需要该库的 MANAGER（管理员等同）。")
@RestController
@RequestMapping("/api/v1/kbs/{kbId}/members")
@Validated
public class KbMemberController {

  private final KbMemberService members;

  public KbMemberController(KbMemberService members) {
    this.members = members;
  }

  @Operation(summary = "成员列表（分页）", description = "按用户名排序。")
  @GetMapping
  public ApiResponse<PageResponse<MemberView>> list(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long kbId,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return ApiResponse.ok(members.list(user, kbId, page, size));
  }

  @Operation(summary = "添加成员或修改角色", description = "已是成员则更新角色；用户不存在 40400。")
  @PostMapping
  public ApiResponse<MemberView> set(
      @AuthenticationPrincipal AuthUser user,
      @PathVariable long kbId,
      @Valid @RequestBody SetMemberRequest request) {
    return ApiResponse.ok(members.set(user, kbId, request.userId(), request.role()));
  }

  @Operation(summary = "移除成员", description = "不是成员 40400。")
  @DeleteMapping("/{userId}")
  public ApiResponse<Void> remove(
      @AuthenticationPrincipal AuthUser user, @PathVariable long kbId, @PathVariable long userId) {
    members.remove(user, kbId, userId);
    return ApiResponse.ok();
  }
}
