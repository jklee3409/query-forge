package io.queryforge.backend.rag.retrieval.candidate.integration;

import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import io.queryforge.backend.rag.retrieval.candidate.repository.ChunkRetrievalRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
class ChunkTextPoolIntegrationTest {

    private static final int LIMIT = 50;
    private static final String MODEL = "intfloat/multilingual-e5-small";
    private static final String EMBEDDING = "[" + String.join(",", Collections.nCopies(384, "0.1")) + "]";

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    private static JdbcTemplate jdbc;
    private static ChunkRetrievalRepository repository;

    private UUID domainId;
    private String documentId;
    private UUID runId;
    private int chunkCount;

    @BeforeAll
    static void migrate() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        repository = new ChunkRetrievalRepository(new NamedParameterJdbcTemplate(dataSource));
    }

    @BeforeEach
    void createDocument() {
        domainId = UUID.randomUUID();
        documentId = "doc-" + domainId;
        chunkCount = 0;
        jdbc.update("""
                INSERT INTO tech_doc_domain (domain_id, domain_key, display_name) VALUES (?, ?, 'Test')
                """, domainId, documentId);
        jdbc.update("""
                INSERT INTO corpus_sources (source_id, source_type, product_name, source_name, base_url)
                VALUES (?, 'html', 'test', 'test', 'https://example.com')
                """, documentId);
        jdbc.update("""
                INSERT INTO corpus_documents (document_id, source_id, product_name, canonical_url, title, raw_checksum,
                    cleaned_checksum, raw_text, cleaned_text, content_type, domain_id)
                VALUES (?, ?, 'test', 'https://example.com/' || ?, 'Guide', 'a', 'a', 'x', 'x', 'html', ?)
                """, documentId, documentId, documentId, domainId);
        runId = jdbc.queryForObject("""
                INSERT INTO corpus_runs (run_type, run_status, trigger_type) VALUES ('import', 'success', 'manual') RETURNING run_id
                """, UUID.class);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void keepsTheMostRelevantChunkWhenManyChunksShareACommonWord(Path path) {
        for (int index = 0; index < 60; index++) {
            insertChunk("The pod runs on a node. Item " + index);
        }
        String expected = insertChunk("A readiness probe tells the kubelet when a pod can accept traffic.");

        assertThat(search(path, List.of("pod", "readiness", "probe")))
                .hasSize(LIMIT)
                .startsWith(expected);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void fillsTheRemainingPlacesWithPartialMatchesOnce(Path path) {
        String onePartialMatch = insertChunk("파드가 실행되는 순서");
        String twoPartialMatches = insertChunk("파드의 프로브가 실패하는 이유");
        String fullTextMatch = insertChunk("Each probe checks one container.");

        assertThat(search(path, List.of("파드", "프로브", "probe")))
                .containsExactly(fullTextMatch, twoPartialMatches, onePartialMatch);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void findsTechnicalTokensWholeOrInPart(Path path) {
        insertChunk("The application starts a container.");
        String expected = insertChunk("Set the port in application.yml before the first start.");

        assertThat(search(path, List.of("application.yml"))).containsExactly(expected);
        assertThat(search(path, List.of("cation.yml"))).containsExactly(expected);
        assertThat(search(path, List.of("application.yml", "@bean", "$home", "--dry-run", "a:b", "/etc/", "_."))).contains(expected);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void acceptsAQuestionMadeOfStopWords(Path path) {
        String expected = insertChunk("What is it?");
        insertChunk("Nothing here.");

        assertThat(search(path, List.of("what", "is", "it"))).containsExactly(expected);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    void searchesOnlyTheRequestedDomain(Path path) {
        insertChunk("The probe of another domain.");
        insertChunk("다른 도메인의 파드가 있다.");
        createDocument();
        String fullTextMatch = insertChunk("The probe of this domain.");
        String partialMatch = insertChunk("이 도메인의 파드가 있다.");

        assertThat(search(path, List.of("probe", "파드"))).containsExactly(fullTextMatch, partialMatch);
    }

    private List<String> search(Path path, List<String> patterns) {
        List<RetrievalDoc> docs = path == Path.DB_ANN
                ? repository.findDbAnnChunkTextPool(EMBEDDING, MODEL, patterns, LIMIT, domainId)
                : repository.findChunkTextPool(patterns, LIMIT, domainId);
        return docs.stream().map(RetrievalDoc::chunkId).toList();
    }

    /** Chunk ids sort in insertion order. */
    private String insertChunk(String text) {
        String chunkId = "chk-%03d-%s".formatted(chunkCount, domainId);
        jdbc.update("""
                INSERT INTO corpus_chunks (chunk_id, document_id, chunk_index_in_document, chunk_index_in_section,
                    section_path_text, chunk_text, char_len, token_len, product_name, content_checksum, import_run_id, domain_id)
                VALUES (?, ?, ?, 0, 'Guide', ?, ?, 10, 'test', 'a', ?, ?)
                """, chunkId, documentId, chunkCount, text, text.length(), runId, domainId);
        jdbc.update("""
                INSERT INTO chunk_embeddings (chunk_id, embedding_model, embedding) VALUES (?, ?, CAST(? AS halfvec))
                """, chunkId, MODEL, EMBEDDING);
        chunkCount++;
        return chunkId;
    }

    private enum Path {DB_ANN, LOCAL}
}
