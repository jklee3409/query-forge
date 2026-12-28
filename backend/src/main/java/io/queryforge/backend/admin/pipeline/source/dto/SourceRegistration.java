package io.queryforge.backend.admin.pipeline.source.dto;

import lombok.Builder;

import java.util.List;

/** 화면이나 API로 등록한 문서 사이트. {@code language}가 비어 있으면 페이지의 언어를 가리지 않는다. */
@Builder
public record SourceRegistration(
        String sourceId,
        String productName,
        List<String> startUrls,
        List<String> allowPrefixes,
        List<String> denyUrlPatterns,
        boolean enabled,
        double requestDelaySeconds,
        int maxDepth,
        int maxPages,
        String language
) {
}
