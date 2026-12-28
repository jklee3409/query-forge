package io.queryforge.backend.admin.console.embedding.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** domainId가 null이면 모든 도메인의 청크를 센다. */
@Repository
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ChunkEmbeddingAdminRepository {

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public long countCorpusChunks(UUID domainId) {
        Long value = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM corpus_chunks
                WHERE (CAST(:domainId AS uuid) IS NULL OR domain_id = :domainId)
                """,
                new MapSqlParameterSource("domainId", domainId),
                Long.class
        );
        return value == null ? 0L : value;
    }

    public long countMaterializedChunkEmbeddings(String embeddingModel, UUID domainId) {
        Long value = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(DISTINCT ce.chunk_id)
                FROM chunk_embeddings ce
                JOIN corpus_chunks c ON c.chunk_id = ce.chunk_id
                WHERE ce.embedding_model = :embeddingModel
                  AND (CAST(:domainId AS uuid) IS NULL OR c.domain_id = :domainId)
                """,
                new MapSqlParameterSource("embeddingModel", embeddingModel).addValue("domainId", domainId),
                Long.class
        );
        return value == null ? 0L : value;
    }

    public Instant findLatestChunkEmbeddingUpdatedAt(String embeddingModel, UUID domainId) {
        List<Instant> rows = jdbcTemplate.query(
                """
                SELECT MAX(ce.updated_at) AS latest_updated_at
                FROM chunk_embeddings ce
                JOIN corpus_chunks c ON c.chunk_id = ce.chunk_id
                WHERE ce.embedding_model = :embeddingModel
                  AND (CAST(:domainId AS uuid) IS NULL OR c.domain_id = :domainId)
                """,
                new MapSqlParameterSource("embeddingModel", embeddingModel).addValue("domainId", domainId),
                (rs, rowNum) -> {
                    Timestamp timestamp = rs.getTimestamp("latest_updated_at");
                    return timestamp == null ? null : timestamp.toInstant();
                }
        );
        return rows.stream().filter(value -> value != null).findFirst().orElse(null);
    }
}
