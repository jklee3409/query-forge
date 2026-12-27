package io.queryforge.backend.agent.integration;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.Map;
import java.util.UUID;

/** Two completed runs over one query. The target lost the expected chunk and changed one setting. */
final class ExperimentFixture {

    static final UUID DATASET = UUID.fromString("00000000-0000-0000-0000-0000000000d1");
    static final UUID BASE = UUID.fromString("00000000-0000-0000-0000-000000000001");
    static final UUID TARGET = UUID.fromString("00000000-0000-0000-0000-000000000002");
    static final UUID DOMAIN = UUID.fromString("00000000-0000-0000-0000-0000000000a1");

    private ExperimentFixture() {
    }

    static void store(NamedParameterJdbcTemplate jdbcTemplate) {
        jdbcTemplate.getJdbcTemplate().execute("TRUNCATE rag_test_run, eval_samples, eval_dataset CASCADE");
        jdbcTemplate.update("""
                INSERT INTO eval_dataset (dataset_id, dataset_key, dataset_name) VALUES (:dataset, 'fixture', 'Fixture');
                INSERT INTO eval_samples (sample_id, split, user_query_ko, query_category, expected_chunk_ids)
                VALUES ('q1', 'test', '필터 순서', 'short_user', '["chk-1"]')
                """, Map.of("dataset", DATASET));
        storeRun(jdbcTemplate, BASE, "2026-01-01T00:00:00Z", 0.05);
        storeRun(jdbcTemplate, TARGET, "2026-01-02T00:00:00Z", 0.1);
        // The base row has no stored rank, as in runs recorded before it was added.
        storeResult(jdbcTemplate, BASE,
                "{\"mode\":\"selective_rewrite\",\"mode_mrr\":0.3333333333333333,\"mode_ndcg\":0.5}");
        storeResult(jdbcTemplate, TARGET,
                "{\"mode\":\"selective_rewrite\",\"mode_mrr\":0.0,\"mode_ndcg\":0.0,\"final_rank\":null}");
    }

    /** The domain searches by text only, so no embedding process is started. */
    static void storeChunk(NamedParameterJdbcTemplate jdbcTemplate) {
        jdbcTemplate.getJdbcTemplate().execute("TRUNCATE corpus_sources, corpus_runs, corpus_documents CASCADE");
        jdbcTemplate.update("DELETE FROM chat_runtime_config WHERE domain_id = :domain", Map.of("domain", DOMAIN));
        jdbcTemplate.update("""
                INSERT INTO tech_doc_domain (domain_id, domain_key, display_name)
                VALUES (:domain, 'agent-fixture', 'Agent fixture') ON CONFLICT (domain_id) DO NOTHING;
                INSERT INTO chat_runtime_config (domain_id, retrieval_backend, retriever_mode)
                VALUES (:domain, 'local', 'bm25_only');
                INSERT INTO corpus_runs (run_id, run_type, run_status, trigger_type)
                VALUES (:run, 'import', 'success', 'manual');
                INSERT INTO corpus_sources (source_id, source_type, product_name, source_name, base_url)
                VALUES ('src-1', 'html', 'spring', 'spring', 'https://example.com');
                INSERT INTO corpus_documents (
                    document_id, source_id, product_name, canonical_url, title, raw_checksum, cleaned_checksum,
                    raw_text, cleaned_text, content_type, domain_id
                ) VALUES ('doc-1', 'src-1', 'spring', 'https://example.com/1', 'Filters', 'a', 'a', 'x', 'x', 'html', :domain);
                INSERT INTO corpus_chunks (
                    chunk_id, document_id, chunk_index_in_document, chunk_index_in_section, section_path_text, chunk_text,
                    char_len, token_len, product_name, content_checksum, import_run_id, domain_id
                ) VALUES ('chk-1', 'doc-1', 0, 0, 'Security', 'FilterChainProxy decides the order of filters.',
                          46, 8, 'spring', 'a', :run, :domain)
                """, Map.of("domain", DOMAIN, "run", UUID.fromString("00000000-0000-0000-0000-0000000000c1")));
    }

    private static void storeRun(NamedParameterJdbcTemplate jdbcTemplate, UUID runId, String createdAt, double threshold) {
        jdbcTemplate.update("""
                INSERT INTO rag_test_run (rag_test_run_id, run_label, status, dataset_id, created_at, metrics_json)
                VALUES (:runId, 'fixture', 'completed', :dataset, CAST(:createdAt AS timestamptz),
                        '{"retrieval":{"summary":[{"mode":"selective_rewrite","ndcg@10":0.5}]}}');
                INSERT INTO rag_test_run_config (rag_test_run_id, config_json)
                VALUES (:runId, jsonb_build_object('snapshot_id', 's1', 'rewrite_threshold', :threshold))
                """, new MapSqlParameterSource(Map.of(
                "runId", runId, "dataset", DATASET, "createdAt", createdAt, "threshold", threshold)));
    }

    private static void storeResult(NamedParameterJdbcTemplate jdbcTemplate, UUID runId, String metrics) {
        jdbcTemplate.update("""
                INSERT INTO rag_test_result_detail (
                    rag_test_run_id, sample_id, raw_query, rewrite_query, rewrite_applied, retrieved_chunks, metric_contribution
                ) VALUES (
                    :runId, 'q1', '필터 순서', '필터 순서', FALSE,
                    '[{"chunk_id":"chk-9","score":0.9},{"chunk_id":"chk-1","score":0.8}]', CAST(:metrics AS jsonb)
                )
                """, Map.of("runId", runId, "metrics", metrics));
    }
}
