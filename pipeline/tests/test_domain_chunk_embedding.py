from __future__ import annotations

import unittest
import uuid
from pathlib import Path
from unittest.mock import patch

import psycopg
from docker.errors import DockerException
from testcontainers.postgres import PostgresContainer

from pipeline.memory import materialize_chunk_embeddings as embedding


MIGRATION_DIR = Path("backend/src/main/resources/db/migration")
MODEL = "sample-model"


class DomainChunkEmbeddingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        try:
            cls.container = PostgresContainer(
                image="pgvector/pgvector:pg16", dbname="query_forge_test", username="query_forge", password="query_forge"
            )
            cls.container.start()
        except DockerException as exc:
            raise unittest.SkipTest(f"Docker unavailable for integration test: {exc}") from exc
        cls.addClassCleanup(cls.container.stop)
        cls.database = {
            "db_host": cls.container.get_container_host_ip(),
            "db_port": int(cls.container.get_exposed_port(5432)),
            "db_name": "query_forge_test",
            "db_user": "query_forge",
            "db_password": "query_forge",
        }
        with cls.connect() as connection:
            for migration in sorted(MIGRATION_DIR.glob("V*.sql"), key=lambda path: int(path.name[1:].split("__")[0])):
                connection.execute(migration.read_text(encoding="utf-8"))

    @classmethod
    def connect(cls) -> psycopg.Connection:
        return psycopg.connect(
            host=cls.database["db_host"],
            port=cls.database["db_port"],
            dbname=cls.database["db_name"],
            user=cls.database["db_user"],
            password=cls.database["db_password"],
            autocommit=True,
        )

    def setUp(self) -> None:
        self.encoded: list[str] = []
        with self.connect() as connection:
            connection.execute("TRUNCATE corpus_sources, corpus_runs, corpus_documents CASCADE")
        self.site = self.insert_domain("site", chunks=5)
        self.existing = self.insert_domain("existing", chunks=2)

    def insert_domain(self, key: str, *, chunks: int) -> str:
        domain_id, run_id, key = str(uuid.uuid4()), str(uuid.uuid4()), f"{key}-{uuid.uuid4().hex[:8]}"
        with self.connect() as connection:
            connection.execute(
                "INSERT INTO tech_doc_domain (domain_id, domain_key, display_name) VALUES (%s, %s, %s)",
                (domain_id, key, key),
            )
            connection.execute(
                "INSERT INTO corpus_runs (run_id, run_type, run_status, trigger_type) VALUES (%s, 'import', 'success', 'manual')",
                (run_id,),
            )
            connection.execute(
                "INSERT INTO corpus_sources (source_id, source_type, product_name, source_name, base_url)"
                " VALUES (%s, 'html', %s, %s, 'https://example.com')",
                (key, key, key),
            )
            connection.execute(
                "INSERT INTO corpus_documents (document_id, source_id, product_name, canonical_url, title, raw_checksum,"
                " cleaned_checksum, raw_text, cleaned_text, content_type, domain_id)"
                " VALUES (%s, %s, %s, %s, 'T', 'a', 'a', 'x', 'x', 'html', %s)",
                (key, key, key, f"https://example.com/{key}", domain_id),
            )
            for index in range(chunks):
                connection.execute(
                    "INSERT INTO corpus_chunks (chunk_id, document_id, chunk_index_in_document, chunk_index_in_section,"
                    " section_path_text, chunk_text, char_len, token_len, product_name, content_checksum, import_run_id, domain_id)"
                    " VALUES (%s, %s, %s, %s, 'S', %s, 4, 1, %s, %s, %s, %s)",
                    (f"{key}-{index}", key, index, index, f"{key} text {index}", key, f"checksum-{index}", run_id, domain_id),
                )
        return domain_id

    def run_embedding(self, *, fail_after: int | None = None) -> dict[str, object]:
        def encode(texts, **_):
            if fail_after is not None and len(self.encoded) >= fail_after:
                raise RuntimeError("stopped")
            self.encoded.extend(texts)
            return [[0.1] * 384 for _ in texts], MODEL, False

        with patch.object(embedding, "encode_passages_with_retriever_config", side_effect=encode):
            return embedding.run_domain_chunk_embedding(
                domain_id=self.site, embedding_model=MODEL, batch_size=2, **self.database
            )

    def embedded(self) -> list[tuple]:
        with self.connect() as connection:
            return connection.execute(
                "SELECT domain_id::text, count(*) FROM chunk_embeddings GROUP BY domain_id"
            ).fetchall()

    def test_only_the_requested_domain_is_embedded_and_rerun_continues(self) -> None:
        with self.assertRaisesRegex(RuntimeError, "stopped"):
            self.run_embedding(fail_after=2)
        self.assertEqual([(self.site, 2)], self.embedded())

        summary = self.run_embedding()
        self.assertEqual((5, 3, 2, 0), tuple(summary[key] for key in (
            "total_chunks", "embedded_chunks", "already_embedded_chunks", "missing_after")))
        self.assertEqual([(self.site, 5)], self.embedded())
        self.assertEqual(5, len(self.encoded))
        self.assertEqual(0, self.run_embedding()["embedded_chunks"])

    def test_changed_chunk_is_embedded_again_but_older_rows_without_checksum_are_kept(self) -> None:
        self.run_embedding()
        with self.connect() as connection:
            connection.execute(
                "UPDATE corpus_chunks SET chunk_text = 'changed', content_checksum = 'new'"
                " WHERE domain_id = %s AND chunk_index_in_document = 0", (self.site,))
            connection.execute(
                "UPDATE corpus_chunks SET content_checksum = 'new' WHERE domain_id = %s AND chunk_index_in_document = 1",
                (self.site,))
            connection.execute(
                "UPDATE chunk_embeddings ce SET metadata = '{}' FROM corpus_chunks c"
                " WHERE c.chunk_id = ce.chunk_id AND c.domain_id = %s AND c.chunk_index_in_document = 1", (self.site,))
        self.encoded.clear()
        self.assertEqual(1, self.run_embedding()["embedded_chunks"])
        self.assertEqual(["changed"], self.encoded)


if __name__ == "__main__":
    unittest.main()
