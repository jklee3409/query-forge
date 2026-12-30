package io.queryforge.backend.admin.pipeline.execution.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.admin.pipeline.artifact.service.DocumentArtifactStoreService;
import io.queryforge.backend.admin.pipeline.configuration.AdminPipelineProperties;
import io.queryforge.backend.admin.pipeline.execution.dto.PipelineExecutionDtos;
import io.queryforge.backend.admin.pipeline.execution.repository.PipelineAdminRepository;
import io.queryforge.backend.admin.pipeline.source.service.SourceCatalogService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PipelineAdminServiceTest {

    private static final UUID ACTIVE_RUN_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final String ACTIVE_RUN_MESSAGE = "다른 파이프라인 실행이 아직 진행 중입니다. runId=" + ACTIVE_RUN_ID;

    @TempDir
    Path repoRoot;
    @Mock
    private AdminPipelineProperties properties;
    @Mock
    private PipelineAdminRepository repository;
    @Mock
    private SourceCatalogService sourceCatalogService;
    @Mock
    private DocumentArtifactStoreService artifactStoreService;
    @Mock
    private PipelineStepPlanFactory stepPlanFactory;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();
    @InjectMocks
    private PipelineAdminService service;

    @Test
    void activeRunIsReportedWithTheSameMessageBeforeAndAfterTheLock() {
        lenient().when(sourceCatalogService.repoRoot()).thenReturn(repoRoot);
        lenient().when(sourceCatalogService.resolveWithinRepo(any(), any())).thenReturn(repoRoot);
        var request = new PipelineExecutionDtos.PipelineRunRequest(
                null, List.of(), List.of("doc-1"), true, "test", "manual", null, null);

        when(repository.findActiveRunId()).thenReturn(Optional.of(ACTIVE_RUN_ID));
        assertThatThrownBy(() -> service.startNormalize(request))
                .isInstanceOf(IllegalStateException.class).hasMessage(ACTIVE_RUN_MESSAGE);

        // Another request starts its run between the first check and the lock.
        when(repository.findActiveRunId()).thenReturn(Optional.empty(), Optional.of(ACTIVE_RUN_ID));
        assertThatThrownBy(() -> service.startNormalize(request))
                .isInstanceOf(IllegalStateException.class).hasMessage(ACTIVE_RUN_MESSAGE);
    }
}
