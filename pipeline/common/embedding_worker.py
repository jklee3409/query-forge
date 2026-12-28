"""질문 임베딩을 한 줄에 하나씩 주고받는 상주 프로세스.

backend가 실행한다. 표준 입력이 닫히거나 정해진 시간 동안 요청이 없으면 스스로 끝난다.
"""

from __future__ import annotations

import argparse
import json
import os
import queue
import sys
import threading
from typing import Any, BinaryIO

try:
    from common.local_retriever import build_retriever_config, embed_query_with_retriever_config
except ModuleNotFoundError:  # pragma: no cover - direct module execution fallback
    from pipeline.common.local_retriever import build_retriever_config, embed_query_with_retriever_config


def embed(request: dict[str, Any]) -> dict[str, Any]:
    config = build_retriever_config(
        {
            "retriever_mode": request["retriever_mode"],
            "dense_embedding_model": request["model"],
            "dense_embedding_required": True,
            "dense_fallback_enabled": False,
            "dense_embedding_device": "cpu",
            "dense_embedding_batch_size": 32,
        }
    )
    embedding, model_name, fallback_used = embed_query_with_retriever_config(
        request["query"],
        retriever_config=config,
        require_real_dense=True,
    )
    return {"embedding": embedding, "model": model_name, "fallback": fallback_used}


def take_over_standard_streams() -> tuple[BinaryIO, BinaryIO]:
    """요청과 응답이 쓰는 통로를 따로 떼어 둔다.

    라이브러리가 표준 출력에 쓰는 글이 응답에 섞이지 않게 한다. Windows에서는 표준 입력을 읽으며 기다리는
    동안 다른 라이브러리가 같은 핸들을 조회하면 멈추므로, 표준 입력도 빈 장치로 바꾼다.
    """
    requests = os.fdopen(os.dup(0), "rb")
    responses = os.fdopen(os.dup(1), "wb")
    empty = os.open(os.devnull, os.O_RDONLY)
    os.dup2(empty, 0)
    os.close(empty)
    os.dup2(2, 1)
    return requests, responses


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--idle-seconds", type=float, required=True)
    args = parser.parse_args()
    requests, responses = take_over_standard_streams()
    pending: queue.Queue[bytes] = queue.Queue()

    def read_requests() -> None:
        for line in requests:
            pending.put(line)
        # 실행한 쪽이 끝났다. 모델을 올리는 중이어도 바로 끝낸다.
        os._exit(0)

    threading.Thread(target=read_requests, daemon=True).start()
    while True:
        try:
            line = pending.get(timeout=args.idle_seconds)
        except queue.Empty:
            os._exit(0)
        request = json.loads(line)
        try:
            response = embed(request)
        except Exception as exception:  # noqa: BLE001 - 실패도 응답으로 돌려준다.
            print(f"[embedding-worker] {type(exception).__name__}: {exception}", file=sys.stderr, flush=True)
            response = {"error": f"{type(exception).__name__}: {exception}"}
        responses.write(json.dumps({"id": request["id"], **response}).encode("utf-8") + b"\n")
        responses.flush()


if __name__ == "__main__":
    main()
