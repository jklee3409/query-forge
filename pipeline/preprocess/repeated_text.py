"""등록한 사이트의 거의 모든 페이지에 똑같이 나오는 문구를 뺀다.

광고나 안내 문구가 청크마다 붙으면 검색 결과가 그 문구에 끌려간다. 같은 블록이 나온 페이지 수를 세어
정한 비율 이상이면 사이트 공통 문구로 본다. 페이지가 적으면 우연히 겹친 것과 구분할 수 없어 빼지 않는다.
바뀐 페이지만 다시 받는 실행도 같은 문구를 빼도록 목록을 파일에 남긴다.
"""

from __future__ import annotations

import json
from collections import Counter
from pathlib import Path
from typing import Any


BlockKey = tuple[str, str]


def _block_key(block: dict[str, Any]) -> BlockKey:
    return str(block.get("type", "")), str(block.get("text", "")).strip()


def find_repeated_blocks(
    pages: list[list[dict[str, Any]]],
    *,
    source_id: str,
    min_pages: int,
    page_ratio: float,
    store_dir: Path | None,
) -> dict[str, Any]:
    """한 사이트의 페이지별 섹션에서 공통 문구를 찾는다. 이번 페이지만으로 판단하기 어려우면 저장한 목록을 쓴다."""
    store_path = store_dir / f"{source_id}.repeated-text.json" if store_dir else None
    saved = json.loads(store_path.read_text(encoding="utf-8")) if store_path and store_path.is_file() else None
    if len(pages) < min_pages or (saved and len(pages) < saved["pages"] * page_ratio):
        return {**saved, "reused": True} if saved else {"pages": len(pages), "blocks": [], "reused": False}

    counts: Counter[BlockKey] = Counter()
    for sections in pages:
        counts.update({_block_key(block) for section in sections for block in section["structural_blocks"]})
    found = {
        "pages": len(pages),
        "blocks": [
            {"type": kind, "text": text, "pages": count}
            for (kind, text), count in counts.most_common()
            if text and count >= len(pages) * page_ratio
        ],
    }
    if store_path:
        store_path.parent.mkdir(parents=True, exist_ok=True)
        store_path.write_text(json.dumps(found, ensure_ascii=False, indent=2), encoding="utf-8")
    return {**found, "reused": False}


def without_blocks(blocks: list[dict[str, Any]], repeated: dict[str, Any]) -> list[dict[str, Any]]:
    keys = {(block["type"], block["text"]) for block in repeated["blocks"]}
    return [block for block in blocks if _block_key(block) not in keys]
