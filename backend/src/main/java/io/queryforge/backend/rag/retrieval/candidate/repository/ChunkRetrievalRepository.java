package io.queryforge.backend.rag.retrieval.candidate.repository;

import io.queryforge.backend.rag.persistence.support.TextSearchSql;
import io.queryforge.backend.rag.retrieval.candidate.model.RetrievalDoc;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ChunkRetrievalRepository {

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public List<RetrievalDoc> findTopChunksByEmbedding(String queryEmbeddingLiteral, int topK) {
        return findTopChunksByEmbedding(queryEmbeddingLiteral, topK, null);
    }

    public List<RetrievalDoc> findTopChunksByEmbedding(String queryEmbeddingLiteral, int topK, UUID domainId) {
        String sql = """
                SELECT c.document_id,
                       c.chunk_id,
                       c.chunk_text,
                       1 - (qe.embedding <=> CAST(:embedding AS halfvec)) AS score
                FROM query_embeddings qe
                JOIN corpus_chunks c ON c.chunk_id = qe.owner_id
                WHERE qe.owner_type = 'chunk'
                  AND qe.embedding_model = 'hash-embedding-v1'
                  AND (:domainId IS NULL OR c.domain_id = :domainId)
                ORDER BY qe.embedding <=> CAST(:embedding AS halfvec)
                LIMIT :topK
                """;
        return jdbcTemplate.query(
                sql,
                new MapSqlParameterSource()
                        .addValue("embedding", queryEmbeddingLiteral)
                        .addValue("topK", topK)
                        .addValue("domainId", domainId),
                (rs, rowNum) -> new RetrievalDoc(
                        rs.getString("document_id"),
                        rs.getString("chunk_id"),
                        rs.getString("chunk_text"),
                        rs.getDouble("score")
                )
        );
    }

    public List<RetrievalDoc> findDbAnnChunkDensePool(
            String queryEmbeddingLiteral,
            String embeddingModel,
            int limit,
            UUID domainId
    ) {
        String sql = """
                SELECT c.document_id,
                       c.chunk_id,
                       c.chunk_text,
                       1 - (ce.embedding <=> CAST(:embedding AS halfvec)) AS score
                FROM chunk_embeddings ce
                JOIN corpus_chunks c ON c.chunk_id = ce.chunk_id
                WHERE ce.embedding_model = :embeddingModel
                  AND (:domainId IS NULL OR c.domain_id = :domainId)
                ORDER BY ce.embedding <=> CAST(:embedding AS halfvec), c.chunk_id
                LIMIT :limit
                """;
        return jdbcTemplate.query(
                sql,
                new MapSqlParameterSource()
                        .addValue("embedding", queryEmbeddingLiteral)
                        .addValue("embeddingModel", embeddingModel)
                        .addValue("limit", Math.max(1, limit))
                        .addValue("domainId", domainId),
                retrievalDocRowMapper()
        );
    }

    public List<RetrievalDoc> findDbAnnChunkTextPool(
            String queryEmbeddingLiteral,
            String embeddingModel,
            List<String> patterns,
            int limit,
            UUID domainId
    ) {
        String searchableChunks = """
                SELECT c.document_id,
                       c.chunk_id,
                       c.chunk_text,
                       1 - (ce.embedding <=> CAST(:embedding AS halfvec)) AS score
                FROM chunk_embeddings ce
                JOIN corpus_chunks c ON c.chunk_id = ce.chunk_id
                LEFT JOIN corpus_documents d ON d.document_id = c.document_id
                WHERE ce.embedding_model = :embeddingModel
                  AND (:domainId IS NULL OR c.domain_id = :domainId)
                """;
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("embedding", queryEmbeddingLiteral)
                .addValue("embeddingModel", embeddingModel)
                .addValue("domainId", domainId);
        return findTextPool(searchableChunks, parameters, patterns, Math.max(1, limit));
    }

    public List<RetrievalDoc> findChunkTextPool(List<String> patterns, int limit, UUID domainId) {
        String searchableChunks = """
                SELECT c.document_id,
                       c.chunk_id,
                       c.chunk_text,
                       0.0 AS score
                FROM corpus_chunks c
                LEFT JOIN corpus_documents d ON d.document_id = c.document_id
                WHERE (:domainId IS NULL OR c.domain_id = :domainId)
                """;
        MapSqlParameterSource parameters = new MapSqlParameterSource().addValue("domainId", domainId);
        return findTextPool(searchableChunks, parameters, patterns, Math.max(1, limit));
    }

    /** Full text search goes first. LIKE fills the remaining places with matches it misses, such as Korean words or parts of a word. */
    private List<RetrievalDoc> findTextPool(
            String searchableChunks,
            MapSqlParameterSource parameters,
            List<String> patterns,
            int limit
    ) {
        if (patterns == null || patterns.isEmpty()) {
            return List.of();
        }
        String termQuery = TextSearchSql.anyTermQuery(patterns, parameters);
        List<RetrievalDoc> pool = new ArrayList<>(findByFullText(searchableChunks, parameters, termQuery, limit));
        if (pool.size() < limit) {
            pool.addAll(findByPattern(searchableChunks, parameters, termQuery, patterns, limit - pool.size()));
        }
        return pool;
    }

    private List<RetrievalDoc> findByFullText(
            String searchableChunks,
            MapSqlParameterSource parameters,
            String termQuery,
            int limit
    ) {
        String sql = searchableChunks + """
                  AND c.search_vector @@ %1$s
                ORDER BY ts_rank(c.search_vector, %1$s) DESC, c.chunk_id
                LIMIT :limit
                """.formatted(termQuery);
        return jdbcTemplate.query(sql, parameters.addValue("limit", limit), retrievalDocRowMapper());
    }

    private List<RetrievalDoc> findByPattern(
            String searchableChunks,
            MapSqlParameterSource parameters,
            String termQuery,
            List<String> patterns,
            int limit
    ) {
        List<String> conditions = patternConditions(patterns, parameters);
        // Chunks that full text search matches are already in the pool.
        String sql = searchableChunks + """
                  AND NOT c.search_vector @@ %s
                  AND %s
                ORDER BY %s DESC, c.chunk_id
                LIMIT :limit
                """.formatted(termQuery, TextSearchSql.anyMatch(conditions), TextSearchSql.matchCount(conditions));
        return jdbcTemplate.query(sql, parameters.addValue("limit", limit), retrievalDocRowMapper());
    }

    private RowMapper<RetrievalDoc> retrievalDocRowMapper() {
        return (rs, rowNum) -> new RetrievalDoc(
                rs.getString("document_id"),
                rs.getString("chunk_id"),
                rs.getString("chunk_text"),
                rs.getDouble("score")
        );
    }

    private List<String> patternConditions(List<String> patterns, MapSqlParameterSource parameters) {
        List<String> conditions = new ArrayList<>();
        for (int index = 0; index < patterns.size(); index++) {
            String name = "chunkPattern" + index;
            parameters.addValue(name, "%" + patterns.get(index).toLowerCase() + "%");
            conditions.add("""
                    (LOWER(COALESCE(c.chunk_text, '')) LIKE :%1$s
                    OR LOWER(COALESCE(c.section_path_text, '')) LIKE :%1$s
                    OR LOWER(COALESCE(d.title, '')) LIKE :%1$s)
                    """.formatted(name));
        }
        return conditions;
    }
}
