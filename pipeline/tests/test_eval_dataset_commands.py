from __future__ import annotations

import json
import sys
import unittest
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch

import psycopg


REPO_ROOT = Path(__file__).resolve().parents[2]


def run_cli(*arguments: str) -> tuple[int, dict]:
    with patch.object(sys, "path", [str(REPO_ROOT / "pipeline"), *sys.path]):
        from pipeline import cli
    with patch.object(sys, "argv", ["cli.py", *arguments]), patch.object(cli, "configure_cli_logging"), \
            redirect_stdout(StringIO()) as output:
        return cli.main(), json.loads(output.getvalue())


class BuildEvalDatasetCommandTest(unittest.TestCase):
    def test_only_prints_guidance(self) -> None:
        with patch.object(psycopg, "connect") as connect:
            code, output = run_cli("build-eval-dataset", "--experiment", "missing-experiment")

        self.assertEqual(code, 0)
        self.assertEqual(output["status"], "skipped")
        self.assertIn("import-eval-jsonl", output["message"])
        connect.assert_not_called()


if __name__ == "__main__":
    unittest.main()
