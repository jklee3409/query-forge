"""등록된 문서 주소만 받는 HTTP 요청.

서버가 사용자가 적은 주소로 접속하므로 내부 서비스에 닿지 않게 막는다.
접속 직전에 이름을 IP로 바꿔 검사하고, 검사한 IP로 바로 연결한다.
"""

from __future__ import annotations

import ipaddress
import re
import socket
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from urllib.parse import unquote, urljoin, urlparse

import requests
from requests.adapters import HTTPAdapter
from urllib3.connection import HTTPConnection, HTTPSConnection
from urllib3.connectionpool import HTTPConnectionPool, HTTPSConnectionPool
from urllib3.exceptions import ConnectTimeoutError, NewConnectionError
from urllib3.util.retry import Retry


COLLECTOR_NAME = "QueryForgeCollector"
USER_AGENT = f"{COLLECTOR_NAME}/0.2 (documentation indexing)"
MAX_REDIRECTS = 5
MAX_RESPONSE_BYTES = 20 * 1024 * 1024
MAX_RESPONSE_SECONDS = 60.0
NAT64_NETWORK = ipaddress.ip_network("64:ff9b::/96")

AddressCheck = Callable[[str], bool]


class BlockedAddressError(Exception):
    """내부망이나 이 PC를 가리키는 주소. 다시 시도해도 같으므로 재시도 대상인 OSError로 두지 않는다."""


class FetchRejectedError(Exception):
    """요청을 보내지 않았거나 응답을 버린 이유."""

    def __init__(self, reason: str, detail: str) -> None:
        super().__init__(detail)
        self.reason = reason


@dataclass(slots=True)
class FetchedPage:
    url: str
    status: int
    content_type: str
    text: str


def is_public_address(address: str) -> bool:
    ip = ipaddress.ip_address(address.split("%", 1)[0])
    if isinstance(ip, ipaddress.IPv6Address):
        # IPv6 주소 안에 IPv4 주소가 들어 있으면 그 주소로 판단한다.
        embedded = ip.ipv4_mapped or ip.sixtofour or (ip.teredo[1] if ip.teredo else None)
        if embedded is None and ip in NAT64_NETWORK:
            embedded = ipaddress.IPv4Address(int(ip) & 0xFFFFFFFF)
        if embedded is not None:
            return is_public_address(str(embedded))
        if ip.is_site_local:
            return False
    return ip.is_global and not ip.is_multicast


def check_url_form(url: str) -> None:
    parsed = urlparse(url)
    if parsed.scheme not in {"http", "https"}:
        raise FetchRejectedError("unsupported_scheme", f"http와 https만 수집합니다: {parsed.scheme}")
    if not parsed.hostname:
        raise FetchRejectedError("invalid_url", "주소에 호스트가 없습니다.")
    if parsed.username is not None or parsed.password is not None:
        raise FetchRejectedError("invalid_url", "주소에 사용자 이름이나 비밀번호를 넣을 수 없습니다.")
    try:
        parsed.port
    except ValueError as exception:
        raise FetchRejectedError("invalid_url", "포트가 올바르지 않습니다.") from exception


def connect_checked(
    host: str,
    port: int,
    *,
    timeout: float | None,
    source_address: tuple[str, int] | None,
    socket_options: list | None,
    address_check: AddressCheck,
) -> socket.socket:
    candidates = socket.getaddrinfo(host.strip("[]"), port, type=socket.SOCK_STREAM)
    addresses = [candidate[4][0] for candidate in candidates]
    # 하나라도 내부 주소면 거부한다. 공개 주소와 섞어 두고 바꿔치기하는 경우를 막는다.
    if not addresses or not all(address_check(address) for address in addresses):
        raise BlockedAddressError(f"내부망 주소로 연결할 수 없습니다: {host}")
    last_error: OSError | None = None
    for family, kind, protocol, _, address in candidates:
        connection = socket.socket(family, kind, protocol)
        try:
            for option in socket_options or ():
                connection.setsockopt(*option)
            if isinstance(timeout, (int, float)):
                connection.settimeout(timeout)
            if source_address:
                connection.bind(source_address)
            connection.connect(address)
            return connection
        except OSError as exception:
            connection.close()
            last_error = exception
    raise last_error or OSError(f"연결하지 못했습니다: {host}")


def guarded_pool_classes(address_check: AddressCheck) -> dict[str, type]:
    def new_connection(connection: HTTPConnection) -> socket.socket:
        try:
            return connect_checked(
                connection._dns_host,
                connection.port,
                timeout=connection.timeout,
                source_address=connection.source_address,
                socket_options=connection.socket_options,
                address_check=address_check,
            )
        except socket.timeout as exception:
            raise ConnectTimeoutError(connection, f"연결 시간이 지났습니다: {connection.host}") from exception
        except OSError as exception:
            raise NewConnectionError(connection, f"연결하지 못했습니다: {exception}") from exception

    class GuardedHTTPConnection(HTTPConnection):
        def _new_conn(self) -> socket.socket:
            return new_connection(self)

    class GuardedHTTPSConnection(HTTPSConnection):
        def _new_conn(self) -> socket.socket:
            return new_connection(self)

    class GuardedHTTPPool(HTTPConnectionPool):
        ConnectionCls = GuardedHTTPConnection

    class GuardedHTTPSPool(HTTPSConnectionPool):
        ConnectionCls = GuardedHTTPSConnection

    return {"http": GuardedHTTPPool, "https": GuardedHTTPSPool}


class GuardedAdapter(HTTPAdapter):
    def __init__(self, address_check: AddressCheck, **kwargs) -> None:
        self._address_check = address_check
        super().__init__(**kwargs)

    def init_poolmanager(self, *args, **kwargs) -> None:
        super().init_poolmanager(*args, **kwargs)
        self.poolmanager.pool_classes_by_scheme = guarded_pool_classes(self._address_check)


def build_session(address_check: AddressCheck = is_public_address) -> requests.Session:
    retry = Retry(
        total=3,
        backoff_factor=0.5,
        status_forcelist=(429, 500, 502, 503, 504),
        allowed_methods=("GET", "HEAD"),
        raise_on_status=False,
    )
    session = requests.Session()
    # 환경 변수의 프록시를 거치면 접속할 IP를 검사할 수 없다.
    session.trust_env = False
    session.headers.update({"User-Agent": USER_AGENT})
    adapter = GuardedAdapter(address_check, max_retries=retry)
    session.mount("http://", adapter)
    session.mount("https://", adapter)
    return session


class PageFetcher:
    """요청 간격, redirect 검사, 응답 크기와 시간 제한을 한곳에서 지킨다."""

    def __init__(
        self,
        address_check: AddressCheck = is_public_address,
        *,
        max_bytes: int = MAX_RESPONSE_BYTES,
        max_seconds: float = MAX_RESPONSE_SECONDS,
    ) -> None:
        self._session = build_session(address_check)
        self._max_bytes = max_bytes
        self._max_seconds = max_seconds
        self._last_finished: float | None = None

    def fetch(
        self,
        url: str,
        *,
        delay_seconds: float,
        allow_redirect: Callable[[str], str | None],
        accept_types: tuple[str, ...] = ("html",),
    ) -> FetchedPage:
        """allow_redirect는 옮겨 갈 주소를 거부할 이유를 돌려준다. 받아도 되면 None이다."""
        current = url
        for _ in range(MAX_REDIRECTS + 1):
            check_url_form(current)
            self._wait(delay_seconds)
            try:
                page, location = self._request(current, accept_types)
            finally:
                self._last_finished = time.monotonic()
            if location is None:
                return page
            current = urljoin(current, location)
            reason = allow_redirect(current)
            if reason is not None:
                raise FetchRejectedError(reason, f"받지 않는 주소로 옮겨 갔습니다: {current}")
        raise FetchRejectedError("too_many_redirects", f"redirect가 {MAX_REDIRECTS}번을 넘었습니다: {url}")

    def _wait(self, delay_seconds: float) -> None:
        if self._last_finished is None:
            return
        remaining = self._last_finished + delay_seconds - time.monotonic()
        if remaining > 0:
            time.sleep(remaining)

    def _request(self, url: str, accept_types: tuple[str, ...]) -> tuple[FetchedPage | None, str | None]:
        started_at = time.monotonic()
        try:
            with self._session.get(url, timeout=(10, 30), allow_redirects=False, stream=True) as response:
                location = self._session.get_redirect_target(response)
                if location is not None:
                    return None, location
                content_type = response.headers.get("content-type", "")
                if response.status_code >= 400:
                    return FetchedPage(url, response.status_code, content_type, ""), None
                if not any(accepted in content_type.lower() for accepted in accept_types):
                    raise FetchRejectedError("unsupported_content_type", f"{content_type or '형식 없음'}: {url}")
                body = self._read_body(response, url, started_at)
                encoding = requests.compat.chardet.detect(body)["encoding"] or response.encoding or "utf-8"
                return FetchedPage(url, response.status_code, content_type, _decode(body, encoding)), None
        except BlockedAddressError as exception:
            raise FetchRejectedError("blocked_address", f"내부망 주소입니다: {url}") from exception

    def _read_body(self, response: requests.Response, url: str, started_at: float) -> bytes:
        body = bytearray()
        for part in response.iter_content(chunk_size=65_536):
            body.extend(part)
            if len(body) > self._max_bytes:
                raise FetchRejectedError("response_too_large", f"응답이 {self._max_bytes}바이트를 넘습니다: {url}")
            if time.monotonic() - started_at > self._max_seconds:
                raise FetchRejectedError("response_too_slow", f"응답이 {self._max_seconds:.0f}초를 넘습니다: {url}")
        return bytes(body)


def _decode(body: bytes, encoding: str) -> str:
    try:
        return str(body, encoding, errors="replace")
    except LookupError:
        return str(body, "utf-8", errors="replace")


@dataclass(slots=True)
class RobotsRules:
    """RFC 9309의 그룹 선택과 가장 긴 규칙 우선을 따른다."""

    rules: list[tuple[bool, str]]
    crawl_delay: float | None
    sitemaps: list[str]
    # Content-Signal에 적힌 사용 조건. 적지 않은 항목은 허용도 금지도 아니다.
    content_signals: dict[str, str] = field(default_factory=dict)

    @classmethod
    def allow_all(cls) -> RobotsRules:
        return cls([], None, [])

    @property
    def forbids_ai_input(self) -> bool:
        """검색한 문서를 AI 답변의 근거로 쓰는 것을 금지했는지 확인한다."""
        return self.content_signals.get("ai-input") == "no"

    @classmethod
    def parse(cls, text: str, agent: str = COLLECTOR_NAME) -> RobotsRules:
        groups: dict[str, tuple[list[tuple[bool, str]], list[float], dict[str, str]]] = {}
        sitemaps: list[str] = []
        current: list[str] = []
        reading_agents = False
        for line in text.lstrip("\ufeff").splitlines():
            key, separator, value = line.split("#", 1)[0].partition(":")
            if not separator:
                continue
            key, value = key.strip().lower(), value.strip()
            if key == "user-agent":
                if not reading_agents:
                    current = []
                reading_agents = True
                current.append(value.split("/", 1)[0].lower())
                groups.setdefault(current[-1], ([], [], {}))
                continue
            if key == "sitemap":
                sitemaps.append(value)
                continue
            reading_agents = False
            for name in current:
                if key in {"allow", "disallow"} and value:
                    groups[name][0].append((key == "allow", value))
                elif key == "crawl-delay":
                    try:
                        groups[name][1].append(float(value))
                    except ValueError:
                        pass
                elif key == "content-signal":
                    for signal in value.split(","):
                        name_part, _, answer = signal.partition("=")
                        # 경로를 앞에 적어 일부만 금지한 경우도 사이트 전체의 뜻으로 읽는다.
                        signal_name = (name_part.split() or [""])[-1].lower()
                        if signal_name and groups[name][2].get(signal_name) != "no":
                            groups[name][2][signal_name] = answer.strip().lower()
        rules, delays, signals = groups.get(agent.lower()) or groups.get("*") or ([], [], {})
        return cls(rules, max(delays, default=None), sitemaps, signals)

    def allows(self, url: str) -> bool:
        parsed = urlparse(url)
        target = unquote(parsed.path or "/") + (f"?{parsed.query}" if parsed.query else "")
        best_length, allowed = -1, True
        for allow, pattern in self.rules:
            if not _matches_robots_pattern(unquote(pattern), target):
                continue
            if len(pattern) > best_length or (len(pattern) == best_length and allow):
                best_length, allowed = len(pattern), allow
        return allowed


def _matches_robots_pattern(pattern: str, target: str) -> bool:
    anchored = pattern.endswith("$")
    body = pattern[:-1] if anchored else pattern
    expression = ".*".join(re.escape(part) for part in re.sub(r"\*+", "*", body).split("*"))
    return re.match(expression + ("$" if anchored else ""), target, re.DOTALL) is not None
