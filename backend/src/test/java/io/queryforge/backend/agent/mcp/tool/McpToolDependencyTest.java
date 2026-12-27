package io.queryforge.backend.agent.mcp.tool;

import io.queryforge.backend.admin.console.evaluation.run.service.RagTestHistoryService;
import io.queryforge.backend.admin.console.evaluation.run.service.RagTestService;
import io.queryforge.backend.admin.console.jobs.service.LlmJobService;
import io.queryforge.backend.rag.provider.chat.gateway.ChatModelGateway;
import io.queryforge.backend.rag.retrieval.rerank.service.CohereRerankService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Tools must not reach a model call or a service that starts or deletes runs, not even through another service. */
class McpToolDependencyTest {

    @Test
    void toolsCannotReachModelCallsOrRunChanges() {
        Set<Class<?>> reachable = reachable(List.of(McpExperimentTools.class, McpDocumentTools.class));

        assertThat(reachable).hasSizeGreaterThan(3).doesNotContain(
                ChatModelGateway.class, CohereRerankService.class,
                LlmJobService.class, RagTestService.class, RagTestHistoryService.class);
    }

    private Set<Class<?>> reachable(List<Class<?>> roots) {
        Set<Class<?>> visited = new LinkedHashSet<>();
        Deque<Class<?>> queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            Class<?> type = queue.removeFirst();
            if (type.getName().startsWith("io.queryforge.") && visited.add(type)) {
                for (Field field : type.getDeclaredFields()) {
                    collect(field.getGenericType(), queue);
                }
            }
        }
        return visited;
    }

    private void collect(Type type, Deque<Class<?>> queue) {
        if (type instanceof Class<?> direct) {
            queue.add(direct);
        } else if (type instanceof ParameterizedType generic) {
            collect(generic.getRawType(), queue);
            for (Type argument : generic.getActualTypeArguments()) {
                collect(argument, queue);
            }
        }
    }
}
