from __future__ import annotations

import argparse
import hashlib
import json
import logging
import re
import time
import warnings
from collections import Counter, deque
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Iterable
from urllib.parse import urljoin, urlparse, urlunparse

import requests
import yaml
from bs4 import BeautifulSoup, XMLParsedAsHTMLWarning
from urllib3.exceptions import LocationParseError
from urllib3.util import parse_url

try:
    from collectors.guarded_fetch import (
        AddressCheck,
        FetchedPage,
        FetchRejectedError,
        PageFetcher,
        RobotsRules,
        is_public_address,
    )
except ModuleNotFoundError:
    from pipeline.collectors.guarded_fetch import (
        AddressCheck,
        FetchedPage,
        FetchRejectedError,
        PageFetcher,
        RobotsRules,
        is_public_address,
    )


LOGGER = logging.getLogger(__name__)
HTML_SUFFIX_RE = re.compile(r"\.html?$", re.IGNORECASE)
SKIP_SUFFIXES = (
    ".pdf",
    ".zip",
    ".jar",
    ".jpg",
    ".jpeg",
    ".png",
    ".gif",
    ".svg",
    ".ico",
    ".css",
    ".js",
    ".map",
    ".txt",
    ".xml",
)
GENERAL_SKIP_SUFFIXES = SKIP_SUFFIXES + (
    ".gz",
    ".tar",
    ".tgz",
    ".whl",
    ".exe",
    ".dmg",
    ".json",
    ".yaml",
    ".yml",
    ".csv",
    ".webp",
    ".avif",
    ".mp3",
    ".mp4",
    ".webm",
    ".woff",
    ".woff2",
    ".ttf",
)
GENERAL_PROFILE = "general"
# 앞 폴더는 git이 추적하는 연구용 문서, 뒤 폴더는 화면에서 등록한 사이트다.
DEFAULT_SOURCE_DIRS = ("configs/app/sources", "data/sources")
DEFAULT_MAX_PAGES = 300
MIN_REQUEST_DELAY_SECONDS = 0.5
MAX_SITEMAP_FILES = 5
VERSION_SEGMENT_RE = re.compile(r"^\d+(?:\.\d+)*(?:[-.][A-Za-z0-9]+)?$")


@dataclass(slots=True)
class SourceConfig:
    source_id: str
    product: str
    start_urls: list[str]
    allow_prefixes: list[str]
    deny_url_patterns: list[str]
    request_delay_seconds: float = 0.2
    max_depth: int = 8
    enabled: bool = True
    metadata: dict[str, Any] | None = None
    # general은 화면에서 등록한 사이트에 쓴다. 비어 있으면 기존 문서의 주소와 ID 규칙을 그대로 따른다.
    collection_profile: str | None = None
    max_pages: int | None = None
    language: str | None = None

    @property
    def is_general(self) -> bool:
        return self.collection_profile == GENERAL_PROFILE


@dataclass(slots=True)
class SourceProgress:
    pages_requested: int = 0
    # 요청한 페이지 가운데 지난 실행에서 받아 둔 것을 쓴 페이지 수
    pages_reused: int = 0
    records_written: int = 0
    fetch_failures: int = 0
    skipped: dict[str, set[str]] = field(default_factory=dict)
    pages_left: set[str] = field(default_factory=set)
    stopped_reason: str | None = None
    robots: dict[str, RobotsRules] = field(default_factory=dict)
    # 언제 어떤 robots.txt를 보고 수집했는지 실행 기록에 남긴다.
    robots_checks: list[dict[str, Any]] = field(default_factory=list)

    def skip(self, reason: str, url: str) -> None:
        self.skipped.setdefault(reason, set()).add(url)

    def skipped_counts(self) -> dict[str, int]:
        return {reason: len(urls) for reason, urls in sorted(self.skipped.items())}


def configure_logging(level: str) -> None:
    logging.basicConfig(
        level=getattr(logging, level.upper(), logging.INFO),
        format="%(asctime)s %(levelname)s %(name)s - %(message)s",
    )


def normalize_url(url: str, base_url: str | None = None) -> str:
    resolved = urljoin(base_url, url) if base_url else url
    parsed = urlparse(resolved)
    path = re.sub(r"/{2,}", "/", parsed.path or "/")
    if path.endswith("/"):
        path = f"{path}index.html"
    normalized = parsed._replace(path=path, params="", query="", fragment="")
    return urlunparse(normalized)


def normalize_page_url(url: str, base_url: str | None = None) -> str:
    """서버가 준 주소를 그대로 쓰되 같은 페이지가 다른 주소로 보이지 않게 맞춘다."""
    resolved = urljoin(base_url, url) if base_url else url
    # 점을 %2e로 적어 허용 범위 밖으로 나가는 주소도 점으로 바꿔 함께 정리한다.
    parsed = parse_url(re.sub(r"%2e", ".", resolved, flags=re.IGNORECASE))
    scheme = (parsed.scheme or "").lower()
    port = parsed.port
    if (scheme, port) in {("http", 80), ("https", 443)}:
        port = None
    path = re.sub(r"/{2,}", "/", parsed.path or "/")
    return parsed._replace(scheme=scheme, port=port, path=path, query=None, fragment=None).url


def page_url(url: str, config: SourceConfig, base_url: str | None = None) -> str:
    return normalize_page_url(url, base_url) if config.is_general else normalize_url(url, base_url)


def normalize_prefix(url: str) -> str:
    parsed = urlparse(url)
    path = re.sub(r"/{2,}", "/", parsed.path or "/")
    if not path.endswith("/"):
        path = f"{path}/"
    normalized = parsed._replace(path=path, params="", query="", fragment="")
    return urlunparse(normalized)


def stable_hash(value: str, prefix: str) -> str:
    digest = hashlib.sha1(value.encode("utf-8")).hexdigest()
    return f"{prefix}_{digest[:16]}"


def source_directories(values: Sequence[str] | None) -> list[Path]:
    return [Path(value) for value in values or DEFAULT_SOURCE_DIRS]


def load_source_configs(config_dirs: Path | Sequence[Path]) -> list[SourceConfig]:
    directories = [config_dirs] if isinstance(config_dirs, Path) else list(config_dirs)
    configs: list[SourceConfig] = []
    owners: dict[str, Path] = {}

    paths = [
        path
        for directory in directories
        for path in sorted(directory.glob("*.yml")) + sorted(directory.glob("*.yaml"))
    ]
    for path in paths:
        payload = yaml.safe_load(path.read_text(encoding="utf-8"))
        if not payload:
            continue

        items: Iterable[dict[str, Any]]
        if isinstance(payload, list):
            items = payload
        elif isinstance(payload, dict) and "sources" in payload:
            items = payload["sources"]
        else:
            items = [payload]

        for item in items:
            if owners.setdefault(item["source_id"], path.parent) != path.parent:
                LOGGER.warning("먼저 읽은 폴더에 같은 source_id가 있어 건너뜁니다: %s (%s)", item["source_id"], path)
                continue
            profile = item.get("collection_profile")
            if profile not in (None, GENERAL_PROFILE):
                raise ValueError(f"Unknown collection_profile: {profile} ({path})")
            is_general = profile == GENERAL_PROFILE
            normalize = normalize_page_url if is_general else normalize_url
            request_delay_seconds = float(item.get("request_delay_seconds", 0.2))
            config = SourceConfig(
                source_id=item["source_id"],
                product=item["product"],
                start_urls=[normalize(url) for url in item["start_urls"]],
                allow_prefixes=[
                    normalize_prefix(normalize(url) if is_general else url)
                    for url in item["allow_prefixes"]
                ],
                deny_url_patterns=item.get("deny_url_patterns", []),
                request_delay_seconds=(
                    max(MIN_REQUEST_DELAY_SECONDS, request_delay_seconds) if is_general else request_delay_seconds
                ),
                max_depth=int(item.get("max_depth", 8)),
                enabled=bool(item.get("enabled", True)),
                metadata=item.get("metadata", {}),
                collection_profile=profile,
                max_pages=min(int(item.get("max_pages") or DEFAULT_MAX_PAGES), DEFAULT_MAX_PAGES) if is_general else None,
                language=item.get("language"),
            )
            if config.enabled:
                configs.append(config)

    if not configs:
        raise FileNotFoundError(f"No source configs found under {', '.join(map(str, directories))}")

    return configs


def is_allowed_url(url: str, config: SourceConfig) -> bool:
    if config.is_general:
        return general_rejection_reason(url, config) is None

    lower_url = url.lower()
    if any(pattern.lower() in lower_url for pattern in config.deny_url_patterns):
        return False

    if not any(url.startswith(prefix) for prefix in config.allow_prefixes):
        return False

    prefix = next(prefix for prefix in config.allow_prefixes if url.startswith(prefix))
    relative_path = url.removeprefix(prefix)
    first_segment = relative_path.split("/", 1)[0]
    if first_segment and VERSION_SEGMENT_RE.match(first_segment):
        return False

    parsed = urlparse(url)
    if parsed.scheme not in {"http", "https"}:
        return False

    if "{" in parsed.path or "}" in parsed.path:
        return False

    if any(parsed.path.lower().endswith(suffix) for suffix in SKIP_SUFFIXES):
        return False

    if not HTML_SUFFIX_RE.search(parsed.path) and not parsed.path.endswith("/index.html"):
        return False

    return True


def general_rejection_reason(url: str, config: SourceConfig) -> str | None:
    parsed = urlparse(url)
    if parsed.scheme not in {"http", "https"}:
        return "unsupported_scheme"
    prefix = next(
        (prefix for prefix in config.allow_prefixes if url.startswith(prefix) or f"{url}/" == prefix),
        None,
    )
    if prefix is None:
        return "out_of_scope"
    path = parsed.path.lower()
    if any(pattern.lower() in path for pattern in config.deny_url_patterns):
        return "excluded_path"
    if VERSION_SEGMENT_RE.match(url.removeprefix(prefix).split("/", 1)[0]):
        return "other_version"
    if path.endswith(GENERAL_SKIP_SUFFIXES):
        return "unsupported_file"
    return None


def redirect_rejection_reason(url: str, config: SourceConfig) -> str | None:
    if config.is_general:
        try:
            reason = general_rejection_reason(normalize_page_url(url), config)
        except LocationParseError:
            return "invalid_url"
        return "redirect_out_of_scope" if reason == "out_of_scope" else reason
    return None if is_allowed_url(normalize_url(url), config) else "redirect_out_of_scope"


def extract_links(
    html: str,
    base_url: str,
    config: SourceConfig,
    progress: SourceProgress | None = None,
) -> list[str]:
    soup = BeautifulSoup(html, "html.parser")
    links: set[str] = set()

    for anchor in soup.select("a[href]"):
        href = anchor.get("href", "").strip()
        if not href or href.startswith(("#", "mailto:", "javascript:")):
            continue

        try:
            normalized = page_url(href, config, base_url)
        except (LocationParseError, ValueError):
            if not config.is_general:
                raise
            continue
        if is_allowed_url(normalized, config):
            links.add(normalized)
        elif progress is not None and config.is_general:
            reason = general_rejection_reason(normalized, config)
            if reason in {"excluded_path", "other_version"}:
                progress.skip(reason, normalized)

    return sorted(links)


def extract_page_metadata(
    html: str,
    requested_url: str,
    response_url: str,
    config: SourceConfig,
    depth: int,
    parent_url: str | None,
) -> dict[str, Any]:
    soup = BeautifulSoup(html, "html.parser")
    canonical_link = soup.select_one("link[rel=canonical]")
    versioned_meta = soup.select_one('meta[name="versioned-url"]')
    version_meta = soup.select_one('meta[name="version"]')
    component_meta = soup.select_one('meta[name="component"]')
    generator_meta = soup.select_one('meta[name="generator"]')
    title_node = soup.select_one("h1.page") or soup.select_one("title")

    canonical_url = page_url(
        canonical_link["href"], config, response_url
    ) if canonical_link and canonical_link.get("href") else page_url(response_url, config)
    if config.is_general and not is_allowed_url(canonical_url, config):
        # 다른 사이트나 허용 범위 밖을 대표 주소로 적은 페이지는 실제로 받은 주소를 쓴다.
        canonical_url = page_url(response_url, config)
    versioned_url = page_url(
        versioned_meta["content"], config, response_url
    ) if versioned_meta and versioned_meta.get("content") else canonical_url
    title = title_node.get_text(" ", strip=True) if title_node else canonical_url
    version = version_meta["content"].strip() if version_meta and version_meta.get("content") else None
    component = component_meta["content"].strip() if component_meta and component_meta.get("content") else None
    language_code = soup.html.get("lang", "en") if soup.html else "en"
    content_hash = hashlib.sha1(html.encode("utf-8")).hexdigest()
    document_id = stable_hash(f"{config.product}:{versioned_url}", "doc")

    return {
        "document_id": document_id,
        "source_id": config.source_id,
        "source_url": requested_url,
        "canonical_url": canonical_url,
        "versioned_url": versioned_url,
        "product": config.product,
        "version_if_available": version,
        "title": title,
        "language_code": language_code,
        "content_hash": content_hash,
        "fetched_at": datetime.now(timezone.utc).isoformat(),
        "html": html,
        "metadata": {
            "component": component,
            "generator": generator_meta["content"] if generator_meta and generator_meta.get("content") else None,
            "crawl_depth": depth,
            "discovered_from": parent_url,
            "response_url": response_url,
            **(config.metadata or {}),
            **({"collection_profile": config.collection_profile} if config.is_general else {}),
        },
    }


def origin_of(url: str) -> str:
    parsed = urlparse(url)
    return f"{parsed.scheme}://{parsed.netloc}"


def leaves_host(url: str) -> Callable[[str], str | None]:
    host = urlparse(url).hostname
    return lambda target: None if urlparse(target).hostname == host else "redirect_out_of_scope"


def load_robots(
    fetcher: PageFetcher,
    url: str,
    config: SourceConfig,
    progress: SourceProgress,
) -> RobotsRules | None:
    """robots.txt가 없으면 모두 허용한다. 확인하지 못하면 None을 돌려주고 수집하지 않는다."""
    robots_url = f"{origin_of(url)}/robots.txt"
    check: dict[str, Any] = {"url": robots_url, "checked_at": datetime.now(timezone.utc).isoformat()}
    progress.robots_checks.append(check)
    try:
        page = fetcher.fetch(
            robots_url,
            delay_seconds=config.request_delay_seconds,
            allow_redirect=leaves_host(robots_url),
            accept_types=("",),
        )
    except (requests.RequestException, FetchRejectedError) as exception:
        LOGGER.warning("[collect] robots.txt를 확인하지 못했습니다: %s (%s)", robots_url, exception)
        check["error"] = type(exception).__name__
        return None
    check["status"] = page.status
    if page.status in {401, 403, 429} or page.status >= 500:
        LOGGER.warning("[collect] robots.txt를 확인하지 못했습니다: %s (HTTP %s)", robots_url, page.status)
        return None
    robots = RobotsRules.allow_all() if page.status >= 400 else RobotsRules.parse(page.text)
    check["rules"] = [f"{'allow' if allow else 'disallow'}: {pattern}" for allow, pattern in robots.rules]
    check["crawl_delay"] = robots.crawl_delay
    check["content_signals"] = robots.content_signals
    return robots


def sitemap_urls(fetcher: PageFetcher, url: str, config: SourceConfig, robots: RobotsRules) -> list[str]:
    host = urlparse(url).hostname
    pending = deque(
        [sitemap for sitemap in robots.sitemaps if urlparse(sitemap).hostname == host]
        or [f"{origin_of(url)}/sitemap.xml"]
    )
    found: dict[str, None] = {}
    seen: set[str] = set()
    while pending and len(seen) < MAX_SITEMAP_FILES:
        sitemap = pending.popleft()
        if sitemap in seen:
            continue
        seen.add(sitemap)
        try:
            page = fetcher.fetch(
                sitemap,
                delay_seconds=request_delay(config, robots),
                allow_redirect=leaves_host(sitemap),
                accept_types=("xml", "text/plain"),
            )
        except (requests.RequestException, FetchRejectedError) as exception:
            LOGGER.info("[collect] sitemap 없이 링크만 따라갑니다: %s (%s)", sitemap, exception)
            continue
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", XMLParsedAsHTMLWarning)
            locations = BeautifulSoup(page.text, "html.parser").find_all("loc")
        for node in locations:
            try:
                target = normalize_page_url(node.get_text(strip=True))
            except (LocationParseError, ValueError):
                continue
            if urlparse(target).path.lower().endswith(".xml"):
                if urlparse(target).hostname == host:
                    pending.append(target)
            elif is_allowed_url(target, config):
                found[target] = None
    return list(found)


def request_delay(config: SourceConfig, robots: RobotsRules) -> float:
    return max(config.request_delay_seconds, robots.crawl_delay or 0.0)


def is_other_language(html_language: str, config: SourceConfig) -> bool:
    if not config.language or not html_language:
        return False
    return re.split(r"[-_]", html_language.strip().lower())[0] != config.language.lower()


def fetch_page(
    fetcher: PageFetcher,
    url: str,
    config: SourceConfig,
    progress: SourceProgress,
    delay_seconds: float,
) -> FetchedPage:
    def allow_redirect(target: str) -> str | None:
        reason = redirect_rejection_reason(target, config)
        if reason is None and config.is_general:
            # 허용 범위가 여러 호스트일 수 있다. 확인한 robots.txt가 없는 호스트로는 옮겨 가지 않는다.
            robots = progress.robots.get(origin_of(page_url(target, config)))
            if robots is None:
                return "robots_unchecked_redirect"
            if not robots.allows(target):
                return "robots_disallowed"
        return reason

    page = fetcher.fetch(url, delay_seconds=delay_seconds, allow_redirect=allow_redirect)
    if page.status >= 400:
        raise requests.HTTPError(f"HTTP {page.status} for url: {page.url}")
    return page


def load_stored_pages(
    path: Path,
    configs: list[SourceConfig],
    max_age_hours: float,
) -> dict[tuple[str, str], dict[str, Any]]:
    """끊긴 실행이 받아 둔 페이지를 (source_id, 요청한 주소)로 찾게 한다.

    등록한 사이트만 이어받는다. 오래된 페이지와 다른 주소로 옮겨 간 페이지는 다시 받는다.
    """
    general_sources = {config.source_id for config in configs if config.is_general}
    oldest = datetime.now(timezone.utc) - timedelta(hours=max_age_hours)
    stored: dict[tuple[str, str], dict[str, Any]] = {}
    with path.open(encoding="utf-8", errors="replace") as lines:
        for line in lines:
            try:
                record = json.loads(line)
            except json.JSONDecodeError:
                # 쓰는 도중에 끊긴 마지막 줄이다.
                continue
            url = record["source_url"]
            if (
                record["source_id"] in general_sources
                and datetime.fromisoformat(record["fetched_at"]) >= oldest
                and normalize_page_url(record["metadata"]["response_url"]) == url
            ):
                stored[(record["source_id"], url)] = record
    return stored


def collect_documents(
    config_dir: Path | Sequence[Path],
    output_path: Path,
    limit: int | None = None,
    source_ids: set[str] | None = None,
    show_examples: bool = False,
    address_check: AddressCheck = is_public_address,
    resume_from: Path | None = None,
    resume_max_age_hours: float = 24.0,
) -> dict[str, Any]:
    configs = load_source_configs(config_dir)
    if source_ids:
        configs = [config for config in configs if config.source_id in source_ids]
        if not configs:
            raise ValueError(f"No matching source_ids found: {sorted(source_ids)}")

    stored_pages = (
        load_stored_pages(resume_from, configs, resume_max_age_hours) if resume_from and resume_from.is_file() else {}
    )
    output_path.parent.mkdir(parents=True, exist_ok=True)
    fetcher = PageFetcher(address_check)
    progress_by_source = {config.source_id: SourceProgress() for config in configs}

    queue: deque[tuple[SourceConfig, str, int, str | None]] = deque()
    for config in configs:
        for start_url in config.start_urls:
            queue.append((config, start_url, 0, None))

    visited_urls: set[str] = set()
    seen_content_hashes: set[str] = set()
    seen_document_ids: set[str] = set()
    fetch_failures = 0
    records_written = 0
    started_at = time.monotonic()
    example_record: dict[str, Any] | None = None

    with output_path.open("w", encoding="utf-8") as sink:
        while queue and (limit is None or records_written < limit):
            config, url, depth, parent_url = queue.popleft()
            if url in visited_urls:
                continue
            progress = progress_by_source[config.source_id]
            delay_seconds = config.request_delay_seconds

            if config.is_general:
                if progress.stopped_reason is None and progress.pages_requested >= config.max_pages:
                    progress.stopped_reason = "max_pages"
                    LOGGER.warning(
                        "[collect] 페이지 상한에 닿아 멈춥니다: source=%s max_pages=%s",
                        config.source_id,
                        config.max_pages,
                    )
                if progress.stopped_reason is not None:
                    progress.pages_left.add(url)
                    continue
                origin = origin_of(url)
                if origin not in progress.robots:
                    robots = load_robots(fetcher, url, config, progress)
                    if robots is None or robots.forbids_ai_input:
                        progress.stopped_reason = "robots_unavailable" if robots is None else "ai_input_disallowed"
                        progress.pages_left.add(url)
                        continue
                    progress.robots[origin] = robots
                    for target in sitemap_urls(fetcher, url, config, robots):
                        queue.append((config, target, 1, f"{origin}/sitemap.xml"))
                robots = progress.robots[origin]
                if not robots.allows(url):
                    visited_urls.add(url)
                    progress.skip("robots_disallowed", url)
                    LOGGER.info("[collect] robots.txt가 금지한 주소입니다: %s", url)
                    continue
                delay_seconds = request_delay(config, robots)
            visited_urls.add(url)
            progress.pages_requested += 1

            LOGGER.info(
                "[collect] source=%s depth=%s queued=%s visited=%s written=%s url=%s",
                config.source_id,
                depth,
                len(queue),
                len(visited_urls),
                records_written,
                url,
            )
            stored = stored_pages.get((config.source_id, url))
            try:
                if stored is not None:
                    page = FetchedPage(stored["metadata"]["response_url"], 200, "text/html", stored["html"])
                    progress.pages_reused += 1
                else:
                    page = fetch_page(fetcher, url, config, progress, delay_seconds)
            except FetchRejectedError as exception:
                progress.skip(exception.reason, url)
                LOGGER.warning(
                    "[collect] skipped source=%s reason=%s url=%s detail=%s",
                    config.source_id,
                    exception.reason,
                    url,
                    exception,
                )
                continue
            except requests.RequestException as exception:
                fetch_failures += 1
                progress.fetch_failures += 1
                LOGGER.warning(
                    "[collect] skipping fetch failure source=%s depth=%s url=%s error=%s",
                    config.source_id,
                    depth,
                    url,
                    exception,
                )
                continue

            html = page.text
            if config.is_general:
                visited_urls.add(page_url(page.url, config))
            record = extract_page_metadata(
                html=html,
                requested_url=url,
                response_url=page.url,
                config=config,
                depth=depth,
                parent_url=parent_url,
            )
            if stored is not None:
                record["fetched_at"] = stored["fetched_at"]
            if config.is_general and is_other_language(record["language_code"], config):
                progress.skip("other_language", url)
                LOGGER.info("[collect] 등록한 언어와 다른 페이지입니다: %s (%s)", url, record["language_code"])
                continue

            links = extract_links(html, page.url, config, progress)
            if depth < config.max_depth:
                for link in links:
                    if link not in visited_urls:
                        queue.append((config, link, depth + 1, page.url))

            if record["content_hash"] in seen_content_hashes:
                LOGGER.debug("Skipping duplicate content for %s", url)
                progress.skip("duplicate", url)
                continue

            if record["document_id"] in seen_document_ids:
                LOGGER.debug("Skipping duplicate document id for %s", url)
                progress.skip("duplicate", url)
                continue

            seen_content_hashes.add(record["content_hash"])
            seen_document_ids.add(record["document_id"])
            sink.write(json.dumps(record, ensure_ascii=False) + "\n")
            # 중간에 끊겨도 받은 페이지까지는 이어받을 수 있게 바로 쓴다.
            sink.flush()
            records_written += 1
            progress.records_written += 1
            example_record = example_record or record
            elapsed_seconds = max(time.monotonic() - started_at, 1e-6)
            docs_per_minute = records_written / elapsed_seconds * 60.0
            LOGGER.info(
                "[collect] document=%s source=%s version=%s written=%s rate=%.2f docs/min title=%s",
                record["document_id"],
                record["source_id"],
                record.get("version_if_available") or "n/a",
                records_written,
                docs_per_minute,
                record.get("title") or "",
            )

    total_elapsed_seconds = max(time.monotonic() - started_at, 1e-6)
    skipped: Counter[str] = Counter()
    for progress in progress_by_source.values():
        skipped.update(progress.skipped_counts())
    summary = {
        "output_path": str(output_path),
        "records_written": records_written,
        "fetch_failures": fetch_failures,
        "urls_seen": len(visited_urls),
        "source_count": len(configs),
        "elapsed_seconds": round(total_elapsed_seconds, 2),
        "records_per_minute": round(records_written / total_elapsed_seconds * 60.0, 2),
        "skipped": dict(sorted(skipped.items())),
        "sources": [
            {
                "source_id": source_id,
                "pages_requested": progress.pages_requested,
                "pages_reused": progress.pages_reused,
                "records_written": progress.records_written,
                "fetch_failures": progress.fetch_failures,
                "skipped": progress.skipped_counts(),
                "stopped_reason": progress.stopped_reason,
                "pages_left": len(progress.pages_left - visited_urls),
                "robots": progress.robots_checks,
            }
            for source_id, progress in progress_by_source.items()
        ],
        "stopped_sources": sorted(
            f"{source_id}:{progress.stopped_reason}"
            for source_id, progress in progress_by_source.items()
            if progress.stopped_reason
        ),
    }

    if show_examples and example_record:
        preview = {
            key: value
            for key, value in example_record.items()
            if key != "html"
        }
        preview["html_preview"] = example_record["html"][:400]
        print(json.dumps(preview, ensure_ascii=False, indent=2))

    return summary


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Collect documentation HTML pages.")
    parser.add_argument(
        "--config-dir",
        action="append",
        default=None,
        help="Directory containing source YAML files. Can be passed multiple times.",
    )
    parser.add_argument(
        "--output",
        default="data/raw/spring_docs_raw.jsonl",
        help="Destination JSONL file for collected raw HTML documents.",
    )
    parser.add_argument(
        "--limit",
        type=int,
        default=None,
        help="Maximum number of pages to write.",
    )
    parser.add_argument(
        "--source-id",
        action="append",
        default=None,
        help="Optional source_id filter. Can be passed multiple times.",
    )
    parser.add_argument(
        "--show-examples",
        action="store_true",
        help="Print a sample raw record preview after collection.",
    )
    parser.add_argument(
        "--log-level",
        default="INFO",
        help="Python logging level.",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    configure_logging(args.log_level)

    summary = collect_documents(
        config_dir=source_directories(args.config_dir),
        output_path=Path(args.output),
        limit=args.limit,
        source_ids=set(args.source_id) if args.source_id else None,
        show_examples=args.show_examples,
    )
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
