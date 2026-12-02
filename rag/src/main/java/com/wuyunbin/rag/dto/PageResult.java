package com.wuyunbin.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.function.Function;

/**
 * 分页响应：通用包装，content 为本页数据，total 为全量计数。
 *
 * <p>注意：与 {@link PageResponse}（网页抓取响应）不同，本类用于分页接口。</p>
 */
@Schema(description = "分页响应")
public record PageResult<T>(

        @Schema(description = "本页数据")
        List<T> content,

        @Schema(description = "当前页码（从 0 开始）")
        int page,

        @Schema(description = "每页大小")
        int size,

        @Schema(description = "总条数")
        long total
) {

    public static PageRequest window(int page, int size) {
        return PageRequest.of(Math.max(0, page), size <= 0 ? 20 : size);
    }

    public static <T> PageResult<T> of(List<T> all, int page, int size) {
        var window = window(page, size);
        int from = (int) Math.min(window.getOffset(), all.size());
        int to = (int) Math.min(window.getOffset() + window.getPageSize(), all.size());
        return new PageResult<>(all.subList(from, to), window.getPageNumber(), window.getPageSize(), all.size());
    }

    public <R> PageResult<R> map(Function<T, R> conversion) {
        return new PageResult<>(content.stream().map(conversion).toList(), page, size, total);
    }
}
