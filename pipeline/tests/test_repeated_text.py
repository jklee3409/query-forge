from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from pipeline.preprocess.normalize_docs import normalize_documents


ADVERTISEMENT = "Try our new assistant"


class RepeatedTextTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def normalize(self, page_numbers: range, *, general: bool = True, advertised: int | None = None) -> tuple[list, dict]:
        rows = []
        for number in page_numbers:
            notice = f"<h2>Notice</h2><p>{ADVERTISEMENT}</p>" if advertised is None or number < advertised else ""
            rows.append({
                "document_id": f"doc_{number}",
                "source_id": "sample",
                "source_url": f"https://example.com/{number}",
                "canonical_url": f"https://example.com/{number}",
                "product": "sample",
                "title": "Sample",
                "html": (
                    f'<article class="doc"><h1 class="page">Page {number}</h1>'
                    f"<div><p>Body {number}.</p>{notice}</div></article>"
                ),
                "metadata": {"collection_profile": "general"} if general else {},
            })
        raw, output = self.root / "raw.jsonl", self.root / "sections.jsonl"
        raw.write_text("\n".join(json.dumps(row) for row in rows), encoding="utf-8")
        summary = normalize_documents(
            raw, output, repeated_min_pages=10, repeated_page_ratio=0.8, repeated_text_dir=self.root / "sources"
        )
        return [json.loads(line) for line in output.read_text(encoding="utf-8").splitlines()], summary

    def test_text_on_most_pages_is_removed_and_recorded(self) -> None:
        sections, summary = self.normalize(range(10), advertised=8)
        self.assertEqual([f"Body {number}." for number in range(10)], [section["cleaned_text"] for section in sections])
        self.assertEqual(
            {"pages": 10, "blocks": [{"type": "paragraph", "text": ADVERTISEMENT, "pages": 8}], "reused": False},
            summary["repeated_text"]["sample"],
        )

    def test_text_on_fewer_pages_and_small_sites_are_kept(self) -> None:
        self.assertEqual(17, len(self.normalize(range(10), advertised=7)[0]))
        self.assertEqual(18, len(self.normalize(range(9))[0]))

    def test_partial_run_uses_the_list_found_with_more_pages(self) -> None:
        self.normalize(range(20))
        sections, summary = self.normalize(range(2))
        self.assertEqual(["Body 0.", "Body 1."], [section["cleaned_text"] for section in sections])
        self.assertTrue(summary["repeated_text"]["sample"]["reused"])

    def test_existing_documents_are_not_changed(self) -> None:
        sections, summary = self.normalize(range(10), general=False)
        self.assertEqual(10, sum(ADVERTISEMENT in section["cleaned_text"] for section in sections))
        self.assertEqual({}, summary["repeated_text"])


if __name__ == "__main__":
    unittest.main()
