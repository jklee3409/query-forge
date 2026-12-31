from __future__ import annotations

import json
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch

import psycopg
from docker.errors import DockerException
from psycopg.rows import dict_row
from testcontainers.postgres import PostgresContainer

from pipeline.datasets import import_eval_jsonl
from pipeline.datasets.register_question_set import register_question_set
from pipeline.eval.runtime import load_eval_samples

from .test_question_set import passage, question, write_question_set


REPO_ROOT = Path(__file__).resolve().parents[2]
MIGRATION_DIR = REPO_ROOT / "backend" / "src" / "main" / "resources" / "db" / "migration"


def run_cli(*arguments: str) -> tuple[int, dict]:
    with patch.object(sys, "path", [str(REPO_ROOT / "pipeline"), *sys.path]):
        from pipeline import cli
    with patch.object(sys, "argv", ["cli.py", *arguments]), patch.object(cli, "configure_cli_logging"), \
            redirect_stdout(StringIO()) as output:
        return cli.main(), json.loads(output.getvalue())


def sample(sample_id: str, query: str) -> dict:
    return {
        "sample_id": sample_id, "split": "test", "user_query_ko": query, "dialog_context": {},
        "expected_doc_ids": ["doc-1"], "expected_chunk_ids": ["chk-1"], "expected_answer_key_points": ["point"],
        "query_category": "short_user", "difficulty": "medium", "single_or_multi_chunk": "single",
        "source_product": "spring", "source_version_if_available": None, "target_method": "A",
    }


def insert_chunk(connection, chunk_id: str, text: str, index: int, domain_id, run_id) -> None:
    connection.execute(
        "INSERT INTO corpus_documents (document_id, source_id, product_name, canonical_url, title, raw_checksum, "
        "cleaned_checksum, raw_text, cleaned_text, content_type, domain_id) "
        "VALUES (%s, 'docs', 'docs', %s, 'Title', 'r', 'c', '', '', 'text/html', %s)",
        (f"doc-{chunk_id}", f"https://docs.example/{chunk_id}", domain_id))
    connection.execute(
        "INSERT INTO corpus_chunks (chunk_id, document_id, chunk_index_in_document, chunk_index_in_section, "
        "section_path_text, chunk_text, char_len, token_len, product_name, content_checksum, import_run_id, domain_id) "
        "VALUES (%s, %s, %s, 0, 'Section', %s, 1, 1, 'docs', 'x', %s, %s)",
        (chunk_id, f"doc-{chunk_id}", index, text, run_id, domain_id))


class BuildEvalDatasetCommandTest(unittest.TestCase):
    def test_only_prints_guidance(self) -> None:
        with patch.object(psycopg, "connect") as connect:
            code, output = run_cli("build-eval-dataset", "--experiment", "missing-experiment")

        self.assertEqual(code, 0)
        self.assertEqual(output["status"], "skipped")
        self.assertIn("import-eval-jsonl", output["message"])
        connect.assert_not_called()


class ImportEvalJsonlCommandTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        try:
            cls.container = PostgresContainer(
                image="pgvector/pgvector:pg16", dbname="query_forge_test", username="query_forge", password="query_forge")
            cls.container.start()
        except DockerException as exc:
            raise unittest.SkipTest(f"Docker unavailable for integration test: {exc}") from exc
        cls.addClassCleanup(cls.container.stop)
        cls.connection = {
            "host": cls.container.get_container_host_ip(), "port": int(cls.container.get_exposed_port(5432)),
            "dbname": "query_forge_test", "user": "query_forge", "password": "query_forge",
        }
        with psycopg.connect(**cls.connection, autocommit=True) as connection:
            for migration in sorted(MIGRATION_DIR.glob("V*.sql"), key=lambda path: int(path.name[1:].split("__")[0])):
                connection.execute(migration.read_text(encoding="utf-8"))

    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "test.jsonl"
        with psycopg.connect(**self.connection) as connection:
            connection.execute("TRUNCATE eval_samples, eval_dataset, corpus_sources, corpus_runs CASCADE")

    def test_adds_new_samples_and_leaves_the_others(self) -> None:
        self._import([sample("kept", "그대로"), sample("same", "같은 질문")])

        summary = self._import([sample("same", "같은 질문"), sample("added", "추가")])

        self.assertEqual(
            (summary["inserted_count"], summary["updated_count"], summary["unchanged_count"]), (1, 0, 1))
        self.assertEqual(self._samples(), {"kept": "그대로", "same": "같은 질문", "added": "추가"})

    def test_refuses_to_change_a_sample_unless_asked(self) -> None:
        self._import([sample("changed", "이전 질문")])
        rows = [sample("added", "추가"), sample("changed", "새 질문")]

        with self.assertRaisesRegex(ValueError, "changed.*--update-existing"):
            self._import(rows)
        self.assertEqual(self._samples(), {"changed": "이전 질문"})

        summary = self._import(rows, update_existing=True)
        self.assertEqual((summary["inserted_count"], summary["updated_count"]), (1, 1))
        self.assertEqual(self._samples(), {"changed": "새 질문", "added": "추가"})

    def test_refuses_a_file_with_two_versions_of_one_sample(self) -> None:
        with self.assertRaisesRegex(ValueError, "twice"):
            self._import([sample("twice", "하나"), sample("twice", "둘")])
        self.assertEqual(self._samples(), {})

    def test_older_commands_with_keep_existing_still_run(self) -> None:
        self._import([sample("kept", "그대로")])
        self._write([sample("added", "추가")])

        code, summary = run_cli(
            "import-eval-jsonl", "--keep-existing", "--eval-dev", str(self.path.with_name("none.jsonl")),
            "--eval-test", str(self.path), "--db-host", self.connection["host"],
            "--db-port", str(self.connection["port"]), "--db-name", self.connection["dbname"])

        self.assertEqual((code, summary["inserted_count"]), (0, 1))
        self.assertEqual(set(self._samples()), {"kept", "added"})

    def test_registers_a_frozen_set_with_its_grades_and_quotes(self) -> None:
        self._corpus({"c1": "text of c1", "c2": "text of c2"})
        manifest = self._question_set()

        summary = self._register(manifest)
        again = self._register(manifest)

        self.assertEqual((summary["inserted_count"], summary["answer_chunks_checked"]), (2, 2))
        self.assertEqual((again["inserted_count"], again["unchanged_count"]), (0, 2))
        self.assertEqual(again["dataset_id"], summary["dataset_id"])
        self.assertFalse(summary["corpus_unchanged"])
        with psycopg.connect(**self.connection) as connection:
            relevance, items, protected = connection.execute(
                "SELECT s.metadata -> 'relevance', d.total_items, d.metadata ->> 'protected_test_split' "
                "FROM eval_samples s JOIN eval_dataset_item i USING (sample_id) JOIN eval_dataset d USING (dataset_id) "
                "WHERE s.sample_id = 'q-dev'").fetchone()
        self.assertEqual([(item["grade"], item["quote"]) for item in relevance], [(2, "quote of c1"), (1, "quote of c2")])
        self.assertEqual((items, protected), (2, "true"))

    def test_stops_when_an_answer_chunk_changed_or_is_missing(self) -> None:
        manifest = self._question_set()
        for texts, message in (({"c1": "text of c1", "c2": "rewritten"}, "changed: c2"), ({"c1": "text of c1"}, "missing: c2")):
            with self.subTest(message):
                self._corpus(texts)
                with self.assertRaisesRegex(ValueError, message):
                    self._register(manifest)
                self.assertEqual(self._samples(), {})

    def test_the_test_split_is_only_loaded_on_request(self) -> None:
        self._corpus({"c1": "text of c1", "c2": "text of c2"})
        dataset_id = self._register(self._question_set())["dataset_id"]
        self._import([sample("older", "보호하지 않는 기존 문항")])

        with psycopg.connect(**self.connection, row_factory=dict_row) as connection:
            def loaded(**options) -> list[str]:
                return [item.sample_id for item in load_eval_samples(connection, **options)]

            self.assertEqual(loaded(dataset_id=dataset_id), ["q-dev"])
            self.assertEqual(loaded(dataset_id=dataset_id, split="test"), ["q-test"])
            self.assertEqual(loaded(), ["q-dev", "older"])

    def _question_set(self) -> Path:
        return write_question_set(self.path.parent, [
            question("q-dev", [passage("c1", 2), passage("c2", 1)]),
            question("q-test", [passage("c2", 2)], split="test"),
        ])

    def _register(self, manifest: Path) -> dict:
        return register_question_set(
            manifest_path=manifest, db_host=self.connection["host"], db_port=self.connection["port"],
            db_name=self.connection["dbname"])

    def _corpus(self, texts: dict[str, str]) -> None:
        with psycopg.connect(**self.connection) as connection:
            connection.execute("TRUNCATE corpus_sources, corpus_runs CASCADE")
            domain_id = connection.execute(
                "INSERT INTO tech_doc_domain (domain_key, display_name) VALUES ('docs', 'Docs') "
                "ON CONFLICT (domain_key) DO UPDATE SET display_name = 'Docs' RETURNING domain_id"
            ).fetchone()[0]
            run_id = connection.execute("INSERT INTO corpus_runs (run_type) VALUES ('import') RETURNING run_id").fetchone()[0]
            connection.execute(
                "INSERT INTO corpus_sources (source_id, source_type, product_name, source_name, base_url, domain_id) "
                "VALUES ('docs', 'html', 'docs', 'Docs', 'https://docs.example', %s)", (domain_id,))
            for index, (chunk_id, text) in enumerate(texts.items()):
                insert_chunk(connection, chunk_id, text, index, domain_id, run_id)

    def _import(self, rows: list[dict], **options) -> dict:
        self._write(rows)
        return import_eval_jsonl.run_eval_jsonl_import(
            eval_dev_path=self.path.with_name("none.jsonl"), eval_test_path=self.path,
            db_host=self.connection["host"], db_port=self.connection["port"], db_name=self.connection["dbname"],
            **options)

    def _write(self, rows: list[dict]) -> None:
        self.path.write_text("\n".join(json.dumps(row, ensure_ascii=False) for row in rows), encoding="utf-8")

    def _samples(self) -> dict[str, str]:
        with psycopg.connect(**self.connection) as connection:
            return dict(connection.execute("SELECT sample_id, user_query_ko FROM eval_samples").fetchall())


if __name__ == "__main__":
    unittest.main()
