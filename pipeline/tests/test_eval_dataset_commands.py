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
from testcontainers.postgres import PostgresContainer

from pipeline.datasets import import_eval_jsonl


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
            connection.execute("TRUNCATE eval_samples CASCADE")

    def test_adds_and_updates_without_deleting_other_samples(self) -> None:
        self._import([sample("kept", "그대로"), sample("changed", "이전 질문")])

        summary = self._import([sample("changed", "새 질문"), sample("added", "추가")])

        self.assertEqual((summary["inserted_count"], summary["updated_count"]), (1, 1))
        self.assertEqual(self._samples(), {"kept": "그대로", "changed": "새 질문", "added": "추가"})

    def test_older_commands_with_keep_existing_still_run(self) -> None:
        self._import([sample("kept", "그대로")])
        self._write([sample("added", "추가")])

        code, summary = run_cli(
            "import-eval-jsonl", "--keep-existing", "--eval-dev", str(self.path.with_name("none.jsonl")),
            "--eval-test", str(self.path), "--db-host", self.connection["host"],
            "--db-port", str(self.connection["port"]), "--db-name", self.connection["dbname"])

        self.assertEqual((code, summary["inserted_count"]), (0, 1))
        self.assertEqual(set(self._samples()), {"kept", "added"})

    def _import(self, rows: list[dict]) -> dict:
        self._write(rows)
        return import_eval_jsonl.run_eval_jsonl_import(
            eval_dev_path=self.path.with_name("none.jsonl"), eval_test_path=self.path,
            db_host=self.connection["host"], db_port=self.connection["port"], db_name=self.connection["dbname"])

    def _write(self, rows: list[dict]) -> None:
        self.path.write_text("\n".join(json.dumps(row, ensure_ascii=False) for row in rows), encoding="utf-8")

    def _samples(self) -> dict[str, str]:
        with psycopg.connect(**self.connection) as connection:
            return dict(connection.execute("SELECT sample_id, user_query_ko FROM eval_samples").fetchall())


if __name__ == "__main__":
    unittest.main()
