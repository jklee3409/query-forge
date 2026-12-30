package io.queryforge.backend.rag.retrieval.agentic.planning.prompt;

import java.util.List;

/** The JSON that {@link PlannerPrompt#SYSTEM_PROMPT} asks the model for. */
public record PlannerResponse(List<Subquery> subqueries) {

    public record Subquery(String query, String intent) {
    }
}
