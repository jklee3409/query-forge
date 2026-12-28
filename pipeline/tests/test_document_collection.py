from __future__ import annotations

import json
import socket
import tempfile
import threading
import unittest
from collections.abc import Callable
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

import yaml

from pipeline.collectors import guarded_fetch
from pipeline.collectors.guarded_fetch import (
    FetchRejectedError,
    PageFetcher,
    RobotsRules,
    is_public_address,
)
from pipeline.collectors.spring_docs_collector import (
    collect_documents,
    extract_links,
    extract_page_metadata,
    load_source_configs,
    normalize_page_url,
)


def page(title: str, *links: str, lang: str = "en", canonical: str | None = None) -> str:
    anchors = "".join(f'<a href="{link}">{link}</a>' for link in links)
    head = f'<link rel="canonical" href="{canonical}">' if canonical else ""
    return (
        f'<html lang="{lang}"><head><title>{title}</title>{head}</head>'
        f"<body><nav>{anchors}</nav><main><h1>{title}</h1><p>{title} body</p></main></body></html>"
    )


class DocumentSite:
    """경로별 응답을 정해 두는 문서 사이트."""

    def __init__(self) -> None:
        self.routes: dict[str, tuple[int, dict[str, str], bytes]] = {}
        self.requested: list[str] = []
        self.user_agents: set[str] = set()
        site = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                site.requested.append(self.path)
                site.user_agents.add(self.headers["User-Agent"])
                status, headers, body = site.routes.get(self.path, (404, {"Content-Type": "text/html"}, b"none"))
                self.send_response(status)
                for name, value in headers.items():
                    self.send_header(name, value)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args) -> None:
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.base = f"http://127.0.0.1:{self.server.server_port}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def html(self, path: str, body: str) -> None:
        self.routes[path] = (200, {"Content-Type": "text/html; charset=utf-8"}, body.encode())

    def text(self, path: str, body: str, content_type: str = "text/plain") -> None:
        self.routes[path] = (200, {"Content-Type": content_type}, body.encode())

    def redirect(self, path: str, target: str) -> None:
        self.routes[path] = (302, {"Location": target}, b"")

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()


class CollectionTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self.site = DocumentSite()
        self.addCleanup(self.site.close)
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.waits: list[float] = []
        self.enterContext(patch.object(guarded_fetch.time, "sleep", self.waits.append))

    def collect(
        self,
        address_check: Callable[[str], bool] | None = None,
        limit: int | None = None,
        resume_from: Path | None = None,
        **overrides,
    ):
        config = {
            "source_id": "sample-docs",
            "product": "sample",
            "start_urls": [f"{self.site.base}/docs/"],
            "allow_prefixes": [f"{self.site.base}/docs/"],
            "deny_url_patterns": [],
            "request_delay_seconds": 0.5,
            "max_depth": 5,
            "collection_profile": "general",
            "max_pages": 50,
            "language": "en",
            **overrides,
        }
        (self.directory / "sample.yaml").write_text(yaml.safe_dump(config), encoding="utf-8")
        output = self.directory / "raw.jsonl"
        summary = collect_documents(
            self.directory,
            output,
            limit=limit,
            address_check=address_check or (lambda address: address == "127.0.0.1"),
            resume_from=resume_from,
        )
        records = [json.loads(line) for line in output.read_text(encoding="utf-8").splitlines()]
        return summary, records

    def paths(self, records: list[dict]) -> list[str]:
        return [record["canonical_url"].removeprefix(self.site.base) for record in records]


class ResumeTest(CollectionTestCase):
    def setUp(self) -> None:
        super().setUp()
        self.site.html("/docs/", page("Home", "a", "b", "c"))
        self.site.html("/docs/a", page("A", "a-child"))
        self.site.html("/docs/b", page("B"))
        self.site.html("/docs/c", page("C"))
        self.site.html("/docs/a-child", page("A child"))
        self.previous = self.directory / "previous.jsonl"

    def interrupt_after(self, count: int, **changes) -> list[dict]:
        """받은 페이지 count개와 쓰다 만 한 줄만 남긴다."""
        _, records = self.collect()
        kept = [{**record, **changes} for record in records[:count]]
        lines = [json.dumps(record) for record in kept]
        self.previous.write_text("\n".join([*lines, json.dumps(records[count])[:80]]), encoding="utf-8")
        self.site.requested.clear()
        return records

    def test_continues_without_requesting_stored_pages(self) -> None:
        complete = self.interrupt_after(2)

        summary, records = self.collect(resume_from=self.previous)

        self.assertEqual(["/robots.txt", "/sitemap.xml", "/docs/b", "/docs/c", "/docs/a-child"], self.site.requested)
        self.assertEqual(
            [{**record, "fetched_at": None} for record in complete],
            [{**record, "fetched_at": None} for record in records],
        )
        self.assertEqual(complete[0]["fetched_at"], records[0]["fetched_at"])
        self.assertEqual((5, 2), (summary["sources"][0]["pages_requested"], summary["sources"][0]["pages_reused"]))

    def test_stored_pages_count_toward_the_page_limit(self) -> None:
        self.interrupt_after(2)
        summary, records = self.collect(resume_from=self.previous, max_pages=3)
        self.assertEqual(3, len(records))
        self.assertEqual(["sample-docs:max_pages"], summary["stopped_sources"])

    def test_current_robots_rules_apply_to_stored_pages(self) -> None:
        self.interrupt_after(2)
        self.site.text("/robots.txt", "User-agent: *\nDisallow: /docs/a")
        _, records = self.collect(resume_from=self.previous)
        self.assertEqual(["/docs/", "/docs/b", "/docs/c"], self.paths(records))

    def test_old_pages_are_requested_again(self) -> None:
        self.interrupt_after(2, fetched_at="2020-01-01T00:00:00+00:00")
        summary, _ = self.collect(resume_from=self.previous)
        self.assertEqual(0, summary["sources"][0]["pages_reused"])
        self.assertIn("/docs/a", self.site.requested)

    def test_missing_previous_file_starts_from_the_beginning(self) -> None:
        summary, records = self.collect(resume_from=self.previous)
        self.assertEqual((5, 0), (len(records), summary["sources"][0]["pages_reused"]))


class GeneralCollectionTest(CollectionTestCase):
    def test_collects_extensionless_and_trailing_slash_pages_at_their_own_address(self) -> None:
        self.site.html("/docs/", page("Home", "intro", "guide/", "guide/?tab=1#top", "logo.png", "/blog/"))
        self.site.html("/docs/intro", page("Intro"))
        self.site.html("/docs/guide/", page("Guide", "../old.html"))
        self.site.html("/docs/old.html", page("Old"))

        summary, records = self.collect()

        self.assertEqual(["/docs/", "/docs/guide/", "/docs/intro", "/docs/old.html"], self.paths(records))
        self.assertNotIn("/docs/index.html", self.site.requested)
        self.assertNotIn("/blog/", self.site.requested)
        self.assertEqual({guarded_fetch.USER_AGENT}, self.site.user_agents)
        self.assertNotIn("Spring", guarded_fetch.USER_AGENT)
        self.assertEqual("general", records[0]["metadata"]["collection_profile"])
        self.assertEqual([], summary["stopped_sources"])

    def test_reads_sitemap_pages_that_no_page_links_to(self) -> None:
        self.site.html("/docs/", page("Home"))
        self.site.html("/docs/hidden", page("Hidden"))
        self.site.text(
            "/sitemap.xml",
            f"<urlset><url><loc>{self.site.base}/docs/hidden</loc></url>"
            f"<url><loc>{self.site.base}/blog/post</loc></url></urlset>",
            "application/xml",
        )

        _, records = self.collect()

        self.assertEqual(["/docs/", "/docs/hidden"], self.paths(records))
        self.assertNotIn("/blog/post", self.site.requested)

    def test_follows_robots_rules_and_crawl_delay(self) -> None:
        self.site.text("/robots.txt", "User-agent: *\nDisallow: /docs/private\nCrawl-delay: 2\n")
        self.site.html("/docs/", page("Home", "private/a", "open"))
        self.site.html("/docs/open", page("Open"))
        self.site.html("/docs/private/a", page("Private"))

        summary, records = self.collect()

        self.assertEqual(["/docs/", "/docs/open"], self.paths(records))
        self.assertNotIn("/docs/private/a", self.site.requested)
        self.assertEqual(1, summary["skipped"]["robots_disallowed"])
        self.assertGreater(max(self.waits), 1.5)

    def test_records_what_robots_said(self) -> None:
        self.site.text(
            "/robots.txt",
            "User-agent: *\nContent-Signal: search=yes, ai-train=no\nAllow: /\nDisallow: /docs/private\nCrawl-delay: 2",
        )
        self.site.html("/docs/", page("Home"))

        summary, records = self.collect()

        self.assertEqual(1, len(records))
        (check,) = summary["sources"][0]["robots"]
        self.assertTrue(check.pop("checked_at"))
        self.assertEqual(
            {
                "url": f"{self.site.base}/robots.txt",
                "status": 200,
                "rules": ["allow: /", "disallow: /docs/private"],
                "crawl_delay": 2.0,
                "content_signals": {"search": "yes", "ai-train": "no"},
            },
            check,
        )

    def test_does_not_collect_when_ai_input_is_disallowed(self) -> None:
        self.site.text("/robots.txt", "User-agent: *\nContent-Signal: search=yes, ai-input=no\nAllow: /")
        self.site.html("/docs/", page("Home"))

        summary, records = self.collect()

        self.assertEqual([], records)
        self.assertEqual(["/robots.txt"], self.site.requested)
        self.assertEqual(["sample-docs:ai_input_disallowed"], summary["stopped_sources"])

    def test_does_not_collect_when_robots_cannot_be_checked(self) -> None:
        self.site.routes["/robots.txt"] = (403, {"Content-Type": "text/plain"}, b"")
        self.site.html("/docs/", page("Home"))

        summary, records = self.collect()

        self.assertEqual([], records)
        self.assertEqual(["/robots.txt"], self.site.requested)
        self.assertEqual(["sample-docs:robots_unavailable"], summary["stopped_sources"])

    def test_stops_at_page_limit_and_records_the_reason(self) -> None:
        self.site.html("/docs/", page("Home", *[f"page-{index}" for index in range(6)]))
        for index in range(6):
            self.site.html(f"/docs/page-{index}", page(f"Page {index}"))

        summary, records = self.collect(max_pages=3)

        self.assertEqual(3, len(records))
        self.assertEqual(["sample-docs:max_pages"], summary["stopped_sources"])
        self.assertEqual(3, summary["sources"][0]["pages_requested"])
        self.assertEqual(4, summary["sources"][0]["pages_left"])

    def test_page_limit_and_interval_cannot_exceed_the_fixed_bounds(self) -> None:
        self.site.html("/docs/", page("Home"))
        self.collect(max_pages=9_999, request_delay_seconds=0.01)

        config = load_source_configs(self.directory)[0]

        self.assertEqual(300, config.max_pages)
        self.assertEqual(0.5, config.request_delay_seconds)

    def test_skips_excluded_paths_and_other_languages(self) -> None:
        self.site.html("/docs/", page("Home", "/docs/ko/", "/docs/de/", "/docs/release-notes/"))
        self.site.html("/docs/ko/", page("홈", lang="ko"))
        self.site.html("/docs/de/", page("Start", "/docs/de/more", lang="de-DE"))
        self.site.html("/docs/release-notes/", page("Notes"))

        summary, records = self.collect(deny_url_patterns=["/ko/", "/release-notes/"])

        self.assertEqual(["/docs/"], self.paths(records))
        self.assertNotIn("/docs/ko/", self.site.requested)
        self.assertNotIn("/docs/de/more", self.site.requested)
        self.assertEqual({"excluded_path": 2, "other_language": 1}, summary["skipped"])

    def test_ignores_canonical_address_outside_the_allowed_range(self) -> None:
        self.site.html("/docs/", page("Home", "a", canonical="https://example.com/"))
        self.site.html("/docs/a", page("A", canonical="https://example.com/"))

        _, records = self.collect()

        self.assertEqual(["/docs/", "/docs/a"], self.paths(records))

    def test_dot_segments_do_not_escape_the_allowed_range(self) -> None:
        self.site.html("/docs/", page("Home", f"{self.site.base}/docs/../admin", "%2e%2e/admin"))
        self.site.html("/admin", page("Admin"))

        _, records = self.collect()

        self.assertEqual(["/docs/"], self.paths(records))
        self.assertFalse(any("admin" in path for path in self.site.requested))


class AddressCheckTest(CollectionTestCase):
    def test_public_address_check_covers_internal_ranges(self) -> None:
        blocked = [
            "127.0.0.1",
            "10.0.0.5",
            "172.16.3.4",
            "192.168.0.1",
            "169.254.169.254",
            "100.64.0.1",
            "0.0.0.0",
            "224.0.0.1",
            "::1",
            "::",
            "fe80::1%eth0",
            "fc00::1",
            "fec0::1",
            "::ffff:127.0.0.1",
            "64:ff9b::7f00:1",
            "2002:7f00:1::",
        ]
        self.assertEqual([], [address for address in blocked if is_public_address(address)])
        self.assertTrue(is_public_address("93.184.216.34"))
        self.assertTrue(is_public_address("2606:4700::6810:85e5"))

    def test_loopback_site_is_never_contacted_by_default(self) -> None:
        self.site.html("/docs/", page("Home"))

        summary, records = self.collect(address_check=is_public_address)

        self.assertEqual([], records)
        self.assertEqual([], self.site.requested)
        self.assertEqual(["sample-docs:robots_unavailable"], summary["stopped_sources"])

    def test_connects_to_the_address_that_was_checked(self) -> None:
        self.site.html("/docs/", page("Home"))
        port = self.site.server.server_port
        answers = iter([["127.0.0.1"], ["10.0.0.9"]])

        def resolve(host, *args, **kwargs):
            return [
                (socket.AF_INET, socket.SOCK_STREAM, 6, "", (address, port))
                for address in next(answers)
            ]

        checked: list[str] = []

        def check(address: str) -> bool:
            checked.append(address)
            return address == "127.0.0.1"

        with patch.object(guarded_fetch.socket, "getaddrinfo", resolve):
            fetched = PageFetcher(check).fetch(
                f"http://docs.example.test:{port}/docs/", delay_seconds=0, allow_redirect=lambda url: None
            )
            with self.assertRaises(FetchRejectedError) as rejected:
                PageFetcher(check).fetch(
                    f"http://docs.example.test:{port}/docs/", delay_seconds=0, allow_redirect=lambda url: None
                )

        self.assertEqual(200, fetched.status)
        self.assertEqual("blocked_address", rejected.exception.reason)
        self.assertEqual(["127.0.0.1", "10.0.0.9"], checked)
        self.assertEqual(1, len(self.site.requested))

    def test_rejects_a_name_that_mixes_public_and_internal_addresses(self) -> None:
        port = self.site.server.server_port
        answers = [
            (socket.AF_INET, socket.SOCK_STREAM, 6, "", (address, port))
            for address in ("93.184.216.34", "127.0.0.1")
        ]
        with patch.object(guarded_fetch.socket, "getaddrinfo", lambda *args, **kwargs: answers):
            with self.assertRaises(FetchRejectedError) as rejected:
                PageFetcher().fetch("http://mixed.example.test/", delay_seconds=0, allow_redirect=lambda url: None)
        self.assertEqual("blocked_address", rejected.exception.reason)

    def test_redirects_are_checked_before_they_are_followed(self) -> None:
        self.site.html("/docs/", page("Home", "moved", "away", "loop"))
        self.site.redirect("/docs/moved", "/docs/new")
        self.site.html("/docs/new", page("New"))
        self.site.redirect("/docs/away", "/internal/status")
        self.site.html("/internal/status", page("Internal"))
        self.site.redirect("/docs/loop", "/docs/loop")

        summary, records = self.collect()

        self.assertEqual(["/docs/", "/docs/new"], self.paths(records))
        self.assertNotIn("/internal/status", self.site.requested)
        self.assertEqual({"redirect_out_of_scope": 1, "too_many_redirects": 1}, summary["skipped"])

    def test_rejects_credentials_and_other_schemes(self) -> None:
        for url in ("ftp://example.com/", "file:///etc/hosts", "http://user:secret@example.com/", "http:///docs"):
            with self.subTest(url=url), self.assertRaises(FetchRejectedError):
                PageFetcher().fetch(url, delay_seconds=0, allow_redirect=lambda target: None)

    def test_stops_reading_large_responses(self) -> None:
        self.site.html("/docs/", "x" * 200_000)
        fetcher = PageFetcher(lambda address: True, max_bytes=100_000)
        with self.assertRaises(FetchRejectedError) as rejected:
            fetcher.fetch(f"{self.site.base}/docs/", delay_seconds=0, allow_redirect=lambda url: None)
        self.assertEqual("response_too_large", rejected.exception.reason)


class RobotsRulesTest(unittest.TestCase):
    def test_uses_own_group_and_longest_rule(self) -> None:
        robots = RobotsRules.parse(
            "# comment only\n"
            "User-agent: *\nDisallow: /\n\n"
            "User-agent: other\nUser-agent: QueryForgeCollector/1.0\n"
            "Allow: /docs/public\nDisallow: /docs/\nDisallow: /*.php$\n"
            "Sitemap: https://example.com/map.xml\n"
        )
        allowed = {
            "https://example.com/": True,
            "https://example.com/docs/a": False,
            "https://example.com/docs/public/a": True,
            "https://example.com/x.php": False,
            "https://example.com/x.php5": True,
        }
        self.assertEqual(allowed, {url: robots.allows(url) for url in allowed})
        self.assertEqual(["https://example.com/map.xml"], robots.sitemaps)

    def test_content_signal_belongs_to_the_group_that_applies(self) -> None:
        text = "User-agent: other\nContent-Signal: ai-input=no\n\nUser-agent: *\nAllow: /"
        self.assertFalse(RobotsRules.parse(text).forbids_ai_input)
        self.assertTrue(RobotsRules.parse("User-agent: *\nContent-Signal: /docs ai-input=no").forbids_ai_input)

    def test_comment_only_file_allows_everything(self) -> None:
        self.assertTrue(RobotsRules.parse("# signals\n# nothing else\n").allows("https://example.com/docs/"))


class ExistingSourceTest(CollectionTestCase):
    """기존 문서의 주소와 문서 ID는 등록 기능을 넣기 전과 같아야 한다."""

    def test_existing_source_keeps_its_address_rules(self) -> None:
        self.site.html("/docs/index.html", page("Home", "guide.html", "topic/", "extensionless"))
        self.site.html("/docs/guide.html", page("Guide"))
        self.site.html("/docs/topic/index.html", page("Topic"))
        self.site.html("/docs/extensionless", page("Extensionless"))

        summary, records = self.collect(
            collection_profile=None, max_pages=None, language=None, request_delay_seconds=0.0
        )

        self.assertEqual(
            ["/docs/index.html", "/docs/guide.html", "/docs/topic/index.html"], self.paths(records)
        )
        self.assertNotIn("/robots.txt", self.site.requested)
        self.assertNotIn("/sitemap.xml", self.site.requested)
        self.assertNotIn("collection_profile", records[0]["metadata"])
        self.assertEqual(0, summary["fetch_failures"])

    def test_tracked_source_document_ids_are_unchanged(self) -> None:
        configs = {config.source_id: config for config in load_source_configs(Path("configs/app/sources"))}
        expected = {
            ("spring-boot-reference", "https://docs.spring.io/spring-boot/reference/using/"): "doc_f62b36497a3b7557",
            ("kubernetes-docs-current", "https://kubernetes.io/docs/concepts/overview/"): "doc_dc70932f49e95123",
            ("docs-python-org-ko-3-14", "https://docs.python.org/ko/3.14/tutorial/index.html"): "doc_3061ec9225fdcf3d",
        }
        actual = {}
        for source_id, url in expected:
            config = configs[source_id]
            self.assertFalse(config.is_general)
            html = page("Title", "next.html", "folder/", "plain")
            record = extract_page_metadata(html, url, url, config, 0, None)
            actual[(source_id, url)] = record["document_id"]
            self.assertFalse(any(link.endswith("/plain") for link in extract_links(html, url, config)))
        self.assertEqual(expected, actual)

    def test_first_directory_wins_for_a_repeated_source_id(self) -> None:
        tracked, registered = self.directory / "tracked", self.directory / "registered"
        for directory, product in ((tracked, "tracked"), (registered, "registered")):
            directory.mkdir()
            (directory / "docs.yaml").write_text(
                yaml.safe_dump(
                    {
                        "source_id": "same",
                        "product": product,
                        "start_urls": ["https://example.com/docs/"],
                        "allow_prefixes": ["https://example.com/docs/"],
                    }
                ),
                encoding="utf-8",
            )
        configs = load_source_configs([tracked, registered, self.directory / "missing"])
        self.assertEqual(["tracked"], [config.product for config in configs])


class PageUrlTest(unittest.TestCase):
    def test_normalizes_without_changing_the_path_style(self) -> None:
        cases = {
            "HTTPS://Docs.Example.com:443/a//b/?x=1#top": "https://docs.example.com/a/b/",
            "http://example.com:8080": "http://example.com:8080/",
            "https://example.com/docs/intro": "https://example.com/docs/intro",
        }
        self.assertEqual(cases, {url: normalize_page_url(url) for url in cases})


if __name__ == "__main__":
    unittest.main()
