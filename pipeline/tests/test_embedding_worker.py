from __future__ import annotations

import json
import subprocess
import sys
import time
import unittest


FAKE_WORKER = """
import sys
from pipeline.common import embedding_worker

def embed(request):
    print("library output on stdout")
    if request["query"] == "error":
        raise RuntimeError("broken")
    return {"embedding": [0.5], "model": request["model"], "fallback": False}

embedding_worker.embed = embed
embedding_worker.main()
"""


class EmbeddingWorkerTest(unittest.TestCase):
    def start(self, idle_seconds: float = 60) -> subprocess.Popen:
        process = subprocess.Popen(
            [sys.executable, "-c", FAKE_WORKER, "--idle-seconds", str(idle_seconds)],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        self.addCleanup(self.stop, process)
        return process

    @staticmethod
    def stop(process: subprocess.Popen) -> None:
        process.kill()
        process.communicate()

    @staticmethod
    def ask(process: subprocess.Popen, request_id: int, query: str) -> dict:
        request = {"id": request_id, "query": query, "retriever_mode": "hybrid", "model": "sample"}
        process.stdin.write(json.dumps(request, ensure_ascii=False).encode("utf-8") + b"\n")
        process.stdin.flush()
        return json.loads(process.stdout.readline())

    def test_answers_one_line_per_request_and_keeps_running_after_an_error(self) -> None:
        process = self.start()
        self.assertEqual({"id": 1, "embedding": [0.5], "model": "sample", "fallback": False}, self.ask(process, 1, "질문"))
        self.assertEqual({"id": 2, "error": "RuntimeError: broken"}, self.ask(process, 2, "error"))
        self.assertEqual(3, self.ask(process, 3, "다음 질문")["id"])

    def test_exits_when_the_backend_goes_away(self) -> None:
        process = self.start()
        self.ask(process, 1, "질문")
        process.stdin.close()
        self.assertEqual(0, process.wait(timeout=5))

    def test_exits_when_idle(self) -> None:
        process = self.start(idle_seconds=0.5)
        self.ask(process, 1, "질문")
        started = time.monotonic()
        self.assertEqual(0, process.wait(timeout=10))
        self.assertLess(time.monotonic() - started, 5)


if __name__ == "__main__":
    unittest.main()
