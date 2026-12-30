package io.queryforge.backend.rag.retrieval.memory.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queryforge.backend.rag.retrieval.memory.model.MemoryCandidate;
import io.queryforge.backend.rag.retrieval.memory.repository.RagMemoryRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class MemoryTextPoolIntegrationTest {

    private static final int LIMIT = 50;
    private static final String MODEL = "intfloat/multilingual-e5-small";
    private static final String EMBEDDING = "[" + String.join(",", Collections.nCopies(384, "0.1")) + "]";

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    private static JdbcTemplate jdbc;
    private static RagMemoryRepository repository;

    private UUID domainId;
    private int memoryCount;

    @BeforeAll
    static void migrate() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        repository = new RagMemoryRepository(new ObjectMapper(), new NamedParameterJdbcTemplate(dataSource));
    }

    @BeforeEach
    void createDomain() {
        domainId = UUID.randomUUID();
        memoryCount = 0;
        jdbc.update("""
                INSERT INTO tech_doc_domain (domain_id, domain_key, display_name) VALUES (?, ?, 'Test')
                """, domainId, "domain-" + domainId);
    }

    @Test
    void keepsTheMostRelevantMemoryWhenManyMemoriesShareACommonWord() {
        for (int index = 0; index < 60; index++) {
            insertMemory("pod가 실행되는 node는? " + index, "[]");
        }
        UUID expected = insertMemory("pod의 readiness probe는 언제 실패해?", "[\"readiness probe\"]");

        assertThat(search(List.of("pod", "readiness", "probe")))
                .hasSize(LIMIT)
                .startsWith(expected);
    }

    @Test
    void ordersPartialMatchesByTheNumberOfMatchedPatterns() {
        UUID onePartialMatch = insertMemory("파드가 실행되는 순서는?", "[]");
        UUID twoPartialMatches = insertMemory("파드의 프로브가 실패하는 이유는?", "[]");

        assertThat(search(List.of("파드", "프로브"))).containsExactly(twoPartialMatches, onePartialMatch);
    }

    @Test
    void acceptsTechnicalTokensAndStopWords() {
        UUID stopWords = insertMemory("What is it?", "[]");
        UUID technicalToken = insertMemory("포트는 application.yml에서 바꿔?", "[\"application.yml\"]");

        assertThat(search(List.of("what", "is", "it"))).containsExactly(stopWords);
        assertThat(search(List.of("application.yml", "@bean", "$home", "--dry-run", "_."))).startsWith(technicalToken);
    }

    private List<UUID> search(List<String> patterns) {
        return repository.findMemoryTextPool(EMBEDDING, MODEL, patterns, LIMIT, "full_gating", domainId,
                        List.of("C"), List.of(), List.of())
                .stream().map(MemoryCandidate::memoryId).toList();
    }

    /** Memory ids sort in insertion order. */
    private UUID insertMemory(String queryText, String glossaryTerms) {
        UUID memoryId = new UUID(memoryCount++, domainId.getLeastSignificantBits());
        String queryId = "query-" + memoryId;
        jdbc.update("INSERT INTO synthetic_query_registry (synthetic_query_id, generation_strategy) VALUES (?, 'C')", queryId);
        jdbc.update("""
                INSERT INTO synthetic_queries_gated (gated_query_id, synthetic_query_id, gating_preset, final_decision)
                VALUES (?, ?, 'full_gating', TRUE)
                """, queryId, queryId);
        jdbc.update("""
                INSERT INTO memory_entries (memory_id, source_gated_query_id, query_text, query_type, generation_strategy,
                    glossary_terms, query_embedding, metadata, domain_id)
                VALUES (?, ?, ?, 'standard', 'C', ?::jsonb, CAST(? AS halfvec), jsonb_build_object('embedding_model', ?::text), ?)
                """, memoryId, queryId, queryText, glossaryTerms, EMBEDDING, MODEL, domainId);
        return memoryId;
    }
}
