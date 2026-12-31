package io.queryforge.backend.agent.domainbuild.service;

import io.queryforge.backend.admin.domain.source.dto.DomainSourceDtos.DomainSource;
import io.queryforge.backend.admin.domain.source.service.DomainSourceService;
import io.queryforge.backend.admin.pipeline.source.service.SourceCatalogService;
import io.queryforge.backend.rag.runtime.configuration.service.ChatRuntimeConfigService;
import io.queryforge.backend.rag.runtime.readiness.dto.ChatReadinessDtos.DomainChunkEmbeddingStatus;
import io.queryforge.backend.rag.runtime.readiness.repository.ChatReadinessRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Whether the documents of a domain are searchable, and whether a build may collect them. */
@Component
@RequiredArgsConstructor
class DomainIndexStatus {

    static final String NOT_INDEXED =
            "연구용 문서가 있는 도메인은 모든 청크가 색인된 뒤에 구축할 수 있습니다. 구축이 연구용 문서를 다시 수집하지는 않습니다.";

    private final ChatReadinessRepository readinessRepository;
    private final ChatRuntimeConfigService chatConfigService;
    private final DomainSourceService sourceService;
    private final SourceCatalogService sourceCatalog;

    long chunkCount(UUID domainId) {
        return find(domainId).domainChunkCount();
    }

    boolean allChunksIndexed(UUID domainId) {
        DomainChunkEmbeddingStatus status = find(domainId);
        return status.domainChunkCount() > 0 && status.materializedChunkCount() == status.domainChunkCount();
    }

    /** Research documents stay as they were collected, because the evaluation questions refer to their chunks. */
    boolean mayCollect(UUID domainId) {
        return sourceCatalog.areRegisteredSites(sourceService.findSources(domainId).stream()
                .filter(DomainSource::active).map(DomainSource::sourceId).toList());
    }

    private DomainChunkEmbeddingStatus find(UUID domainId) {
        return readinessRepository.findDomainChunkEmbeddingStatus(
                domainId, chatConfigService.getConfig(domainId).denseEmbeddingModel());
    }
}
