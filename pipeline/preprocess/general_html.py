"""구조를 모르는 문서 사이트의 HTML을 normalize_docs가 읽는 모양으로 바꾼다.

본문만 남기고, 제목 단위로 section을 만들고, 줄마다 태그로 나뉜 코드를 원래 글자로 되돌린다.
화면에서 등록한 사이트에만 쓴다. 기존 문서는 normalize_docs의 규칙을 그대로 따른다.
"""

from __future__ import annotations

import re
from collections.abc import Iterator

from bs4 import BeautifulSoup, Comment, NavigableString, Tag


HEADING_RE = re.compile(r"^h[1-6]$")
LANGUAGE_CLASS_RE = re.compile(r"^(?:language|lang|highlight)-([A-Za-z0-9_+#-]+)$")
CONTAINER_TAGS = {
    "article",
    "blockquote",
    "body",
    "center",
    "details",
    "div",
    "figure",
    "figcaption",
    "header",
    "hgroup",
    "main",
    "section",
    "summary",
}
BLOCK_TAGS = CONTAINER_TAGS | {"p", "pre", "table", "ul", "ol", "dl", "hr", "h1", "h2", "h3", "h4", "h5", "h6"}
REMOVED_SELECTORS = (
    "script",
    "style",
    "noscript",
    "template",
    "svg",
    "iframe",
    "nav",
    "aside",
    "footer",
    "form",
    "button",
    "[role=navigation]",
    "[role=search]",
    "[role=contentinfo]",
    "[aria-hidden=true]",
    "[hidden]",
    ".headerlink",
    ".hash-link",
    ".breadcrumbs",
    ".breadcrumb",
    ".toc",
    ".table-of-contents",
)


def extract_general_article(html: str) -> tuple[Tag, str] | None:
    """본문과 본문을 찾은 위치를 돌려준다. 위치가 body면 메뉴가 섞였을 수 있다."""
    soup = BeautifulSoup(html, "html.parser")
    content, origin = _find_content(soup)
    if content is None:
        return None
    _restore_code_blocks(soup, content)
    for selector in REMOVED_SELECTORS:
        for node in content.select(selector):
            node.decompose()
    for header in content.find_all("header"):
        if header.find("h1") is None:
            header.decompose()
    for comment in content.find_all(string=lambda text: isinstance(text, Comment)):
        comment.extract()
    _remove_link_lists(content, only_fragments=origin != "body")
    return _build_sections(soup, content), origin


def _find_content(soup: BeautifulSoup) -> tuple[Tag | None, str]:
    main = soup.select_one("main") or soup.select_one("[role=main]")
    articles = [
        article
        for article in (main or soup).find_all("article")
        if article.find_parent("article") is None
    ]
    if len(articles) == 1:
        return articles[0], "article"
    if main is not None:
        return main, "main"
    for selector in ("div#content", "div.body", "div.content"):
        nodes = soup.select(selector)
        if len(nodes) == 1:
            return nodes[0], selector
    return soup.body, "body"


def _restore_code_blocks(soup: BeautifulSoup, content: Tag) -> None:
    # 줄 번호와 코드를 두 칸으로 나눈 표는 코드 칸만 남긴다.
    for table in content.find_all("table"):
        code_cell = table.select_one("td.code pre, td.rouge-code pre")
        if code_cell is not None:
            table.replace_with(code_cell.extract())
    for pre in content.find_all("pre"):
        language = _code_language(pre)
        for node in pre.select("button, .linenos, .lineno, .linenumber"):
            node.decompose()
        for line_break in pre.find_all("br"):
            line_break.replace_with("\n")
        lines = pre.select(".token-line, .line")
        text = pre.get_text()
        if len(lines) > 1 and text.strip("\n").count("\n") < len(lines) - 1:
            text = "\n".join(line.get_text().rstrip("\n") for line in lines)
        pre.clear()
        code = soup.new_tag("code")
        if language:
            code["class"] = [f"language-{language}"]
        code.string = text
        pre.append(code)


def _code_language(pre: Tag) -> str | None:
    candidates = [pre.find("code"), pre, *list(pre.parents)[:3]]
    for node in candidates:
        if not isinstance(node, Tag):
            continue
        for name in node.get("class") or []:
            matched = LANGUAGE_CLASS_RE.match(name)
            if matched and matched.group(1) not in {"source", "default"}:
                return matched.group(1).lower()
    return None


def _remove_link_lists(content: Tag, *, only_fragments: bool) -> None:
    """목차처럼 링크만 모아 둔 목록을 지운다. 본문을 찾았으면 페이지 안 목차만 지운다."""
    for node in content.find_all(["ul", "ol"]):
        if node.decomposed:
            continue
        links = node.find_all("a", href=True)
        text_length = len(node.get_text("", strip=True))
        link_length = sum(len(link.get_text("", strip=True)) for link in links)
        if len(links) < 2 or link_length < text_length * 0.9:
            continue
        if not only_fragments or all(link["href"].startswith("#") for link in links):
            node.decompose()


def _build_sections(soup: BeautifulSoup, content: Tag) -> Tag:
    article = soup.new_tag("article")
    # normalize_docs는 첫 소제목 앞의 글을 preamble 상자에서 읽는다.
    preamble = soup.new_tag("div", id="preamble")
    article.append(preamble)
    open_sections: list[tuple[int, Tag]] = []
    has_title = False
    for node in _linear_blocks(soup, content):
        if not HEADING_RE.match(node.name):
            (open_sections[-1][1] if open_sections else preamble).append(node)
            continue
        if not node.get_text("", strip=True):
            continue
        level = int(node.name[1])
        if level == 1 and not has_title:
            has_title = True
            article.insert(0, node)
            continue
        while open_sections and open_sections[-1][0] >= level:
            open_sections.pop()
        section = soup.new_tag("section")
        section.append(node)
        (open_sections[-1][1] if open_sections else article).append(section)
        open_sections.append((level, section))
    return article


def _linear_blocks(soup: BeautifulSoup, container: Tag) -> Iterator[Tag]:
    """중첩된 상자를 풀어 제목, 문단, 코드, 표, 목록을 문서 순서대로 돌려준다."""
    inline: list[NavigableString | Tag] = []

    def paragraph() -> Iterator[Tag]:
        if any(_text_of(node).strip() for node in inline):
            wrapped = soup.new_tag("p")
            for node in inline:
                wrapped.append(node.extract())
            yield wrapped
        inline.clear()

    section_id = container.get("id") if container.name in {"section", "div"} else None
    for child in list(container.children):
        if isinstance(child, NavigableString):
            inline.append(child)
            continue
        if child.name not in BLOCK_TAGS and child.find(BLOCK_TAGS) is None:
            inline.append(child)
            continue
        yield from paragraph()
        if HEADING_RE.match(child.name):
            if section_id and not child.get("id"):
                child["id"] = section_id
                section_id = None
            yield child.extract()
        elif child.name in {"p", "pre", "table", "ul", "ol", "dl"}:
            yield child.extract()
        elif child.name != "hr":
            yield from _linear_blocks(soup, child)
    yield from paragraph()


def _text_of(node: NavigableString | Tag) -> str:
    return node.get_text() if isinstance(node, Tag) else str(node)
