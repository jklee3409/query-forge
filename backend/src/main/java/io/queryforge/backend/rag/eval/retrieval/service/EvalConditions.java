package io.queryforge.backend.rag.eval.retrieval.service;

import io.queryforge.backend.rag.eval.retrieval.dto.RagRetrievalEvalDtos.RagEvalCondition;
import io.queryforge.backend.rag.retrieval.candidate.dto.RetrievalDtos.RetrievalRuntime;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.rewrite.dto.RewriteDtos.GenerationDiagnostics;
import io.queryforge.backend.rag.runtime.configuration.dto.ChatConfigDtos.ChatRuntimeConfigResponse;

import java.util.List;

import static io.queryforge.backend.rag.eval.retrieval.service.EvalRuntimeConfigService.nonNullList;
import static io.queryforge.backend.rag.eval.retrieval.service.EvalRuntimeConfigService.normalizeText;

/** Describes the condition a search ran under, from the values that were passed to it. */
final class EvalConditions {

    private EvalConditions() {
    }

    static RagEvalCondition raw(RetrievalRuntime runtime, String rerankerModel) {
        return new RagEvalCondition(false, false, 0, false, null, List.of(), List.of(),
                runtime.retrieverMode(), runtime.denseEmbeddingModel(), rerankerModel, null);
    }

    static RagEvalCondition rewrite(
            ChatRuntimeConfigResponse config, RetrievalRuntime runtime, boolean memoryEnabled,
            List<MemoryCandidate> memories, Boolean anchors, String rerankerModel, GenerationDiagnostics generation
    ) {
        String model = generation == null || !generation.attempted()
                ? null : generation.provider() + ":" + generation.model();
        return new RagEvalCondition(true, memoryEnabled, memories.size(), anchors,
                memoryEnabled ? normalizeText(config.gatingPreset(), "full_gating") : null,
                memoryEnabled ? nonNullList(config.sourceGatingBatchIds()) : List.of(),
                memoryEnabled ? nonNullList(config.sourceGatingRunIds()) : List.of(),
                runtime.retrieverMode(), runtime.denseEmbeddingModel(), rerankerModel, model);
    }
}
