package com.implmind.server.common.response;

import com.baomidou.mybatisplus.core.metadata.IPage;
import java.util.List;
import java.util.function.Function;

/** 分页响应：{@code {items, total, page, size}}（ARCHITECTURE.md 5.1）。 */
public record PageResponse<T>(List<T> items, long total, long page, long size) {

  public static <E, T> PageResponse<T> of(IPage<E> page, Function<E, T> mapper) {
    return new PageResponse<>(
        page.getRecords().stream().map(mapper).toList(),
        page.getTotal(),
        page.getCurrent(),
        page.getSize());
  }
}
