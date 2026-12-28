from __future__ import annotations

import hashlib
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from pipeline.preprocess import chunk_docs
from pipeline.preprocess.normalize_docs import normalize_document, normalize_documents


GENERAL = {"collection_profile": "general"}


def raw_record(html: str, metadata: dict | None = None) -> dict:
    return {
        "document_id": "doc_sample",
        "source_id": "sample",
        "source_url": "https://example.com/docs/a",
        "canonical_url": "https://example.com/docs/a",
        "product": "sample",
        "title": "Sample",
        "html": html,
        "metadata": metadata or {},
    }


def sections(html: str) -> list[dict]:
    return normalize_document(raw_record(html, dict(GENERAL)))


class GeneralHtmlTest(unittest.TestCase):
    def test_keeps_only_the_article_and_splits_it_by_heading(self) -> None:
        result = sections(
            """
            <body><header>Site header</header><nav>Side menu</nav>
            <main><div class="grid"><aside>Ads</aside><article>
              <nav>Breadcrumb</nav>
              <h1 id="top">Guide<a class="headerlink">¶</a></h1>
              <p>Intro text.</p>
              <div class="wrapper">
                <h2 id="install">Install</h2><p>Run the installer.</p>
                <h3>Windows</h3><div>Plain <b>text</b> in a box</div>
                <h2>Use</h2><ul><li>First</li><li>Second</li></ul>
              </div>
              <footer>Edit this page</footer>
            </article></div></main><footer>Copyright</footer></body>
            """
        )
        self.assertEqual(
            [
                ("Guide", "Intro text."),
                ("Guide > Install", "Run the installer."),
                ("Guide > Install > Windows", "Plain text in a box"),
                ("Guide > Use", "First\nSecond"),
            ],
            [(section["section_path"], section["cleaned_text"]) for section in result],
        )
        self.assertEqual("install", result[1]["section_anchor"])
        self.assertEqual("article", result[0]["metadata"]["content_origin"])

    def test_restores_highlighted_code(self) -> None:
        result = sections(
            """
            <main><h1>Code</h1>
            <div class="language-python highlight"><pre><span></span><code><span class="kn">from</span><span
            > </span><span class="nn">app</span> <span class="kn">import</span> run
<span class="k">def</span> <span class="nf">main</span>():
    run()
</code></pre></div>
            <pre><code class="language-bash"><span class="token-line">one<br></span><span class="token-line">two<br></span></code></pre>
            <table class="highlighttable"><tr><td class="linenos"><pre>1
2</pre></td><td class="code"><pre>a = 1
b = 2</pre></td></tr></table></main>
            """
        )
        blocks = [block for block in result[0]["structural_blocks"] if block["type"] == "code"]
        self.assertEqual(
            [
                ("python", "from app import run\ndef main():\n    run()"),
                ("bash", "one\ntwo"),
                (None, "a = 1\nb = 2"),
            ],
            [(block["language"], block["text"]) for block in blocks],
        )

    def test_drops_in_page_table_of_contents_but_keeps_link_lists_in_the_article(self) -> None:
        result = sections(
            """
            <main><h1>Title</h1>
            <ul><li><a href="#a">First part</a></li><li><a href="#b">Second part</a></li></ul>
            <ul><li><a href="/docs/x">Next guide</a></li><li><a href="/docs/y">Reference</a></li></ul></main>
            """
        )
        self.assertEqual("Next guide\nReference", result[0]["cleaned_text"])

    def test_reports_pages_without_a_known_content_position(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            source, target = Path(directory) / "raw.jsonl", Path(directory) / "sections.jsonl"
            pages = ["<body><h1>A</h1><p>Text</p></body>", "<body><main><h1>B</h1><p>Text</p></main></body>"]
            source.write_text(
                "\n".join(json.dumps(raw_record(page, dict(GENERAL))) for page in pages), encoding="utf-8"
            )
            summary = normalize_documents(source, target)
        self.assertEqual({"body": 1, "main": 1}, summary["content_origins"])


class GlossaryRuleTest(unittest.TestCase):
    TEXT = "Spring Boot reads server.port.value and uses com.example.app:demo with @app.get"

    def terms(self, metadata: dict) -> dict[str, str]:
        section = {
            "document_id": "doc",
            "section_id": "sec",
            "product": "sample",
            "cleaned_text": self.TEXT,
            "structural_blocks": [],
            "metadata": metadata,
        }
        settings = chunk_docs.load_settings(Path("configs/app/chunking.yml")).glossary
        with patch.object(chunk_docs, "extract_anchor_keyphrases", return_value=[]):
            records = chunk_docs.extract_glossary_terms({"doc": [section]}, settings)
        return {record["canonical_form"]: record["term_type"] for record in records}

    def test_registered_sites_do_not_use_spring_rules(self) -> None:
        existing, general = self.terms({}), self.terms(GENERAL)
        self.assertEqual({"spring_product", "config_key", "dependency_artifact"}, set(existing.values()) - set(general.values()))
        self.assertEqual("annotation", general["@app.get"])

    def test_terms_are_not_extracted_from_registered_sites(self) -> None:
        documents = {"existing": [{"metadata": {}}], "site": [{"metadata": GENERAL}]}
        self.assertEqual(["existing"], list(chunk_docs.without_registered_sites(documents)))


class ExistingDocumentTest(unittest.TestCase):
    """기존 문서의 HTML은 등록 기능을 넣기 전과 같은 섹션과 청크로 바뀌어야 한다."""

    PAGES = {
        "antora": (
            '<body><nav>Menu</nav><article class="doc"><h1 class="page">Guide</h1><div id="preamble"><div class="sectionbody">'
            '<div class="paragraph"><p>Intro.</p></div></div></div><div class="sect1"><h2 id="_use">Use</h2>'
            '<div class="sectionbody"><div class="listingblock"><pre><code class="language-java"><span>class</span> A {}</code></pre>'
            "</div></div></div></article></body>"
        ),
        "sphinx": (
            '<body><div class="sphinxsidebar">Menu</div><div class="body"><section id="a"><h1>제목<a class="headerlink">¶</a></h1>'
            "<p>본문입니다.</p><section id=\"b\"><h2>소제목</h2><pre><span>x</span> = 1</pre></section></section></div></body>"
        ),
        "body": (
            "<body><nav>Menu</nav><main><h1>Overview</h1><div><p>Text.</p><h2>Part</h2><ul><li>One</li></ul></div></main>"
            "<footer><p>Footer</p></footer></body>"
        ),
    }
    EXPECTED = {
        "antora": "520dd8abfae11369fdb768ce93b1e0b0e05fe789",
        "sphinx": "e430c723958daf09728938c80c844bc79c55ae92",
        "body": "92b61b4f6d9f2b7d74089fba2ebbcb10d94a31d8",
    }

    def fingerprint(self, name: str) -> str:
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {"QUERY_FORGE_SKIP_GLOSSARY": "true"}):
            root = Path(directory)
            (root / "raw.jsonl").write_text(json.dumps(raw_record(self.PAGES[name])), encoding="utf-8")
            normalize_documents(root / "raw.jsonl", root / "sections.jsonl")
            chunk_docs.build_chunks_and_glossary(
                input_path=root / "sections.jsonl",
                output_chunks_path=root / "chunks.jsonl",
                output_glossary_path=root / "glossary.jsonl",
                output_relations_sql_path=root / "relations.sql",
                output_visualization_path=root / "visualization.md",
                config_path=Path("configs/app/chunking.yml"),
            )
            content = (root / "sections.jsonl").read_bytes() + (root / "chunks.jsonl").read_bytes()
        return hashlib.sha1(content.replace(b"\r\n", b"\n")).hexdigest()

    def test_sections_and_chunks_are_unchanged(self) -> None:
        self.assertEqual(self.EXPECTED, {name: self.fingerprint(name) for name in self.PAGES})


if __name__ == "__main__":
    unittest.main()
