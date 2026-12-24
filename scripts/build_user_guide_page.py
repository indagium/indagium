#!/usr/bin/env python3
"""Builds the website's user guide page (https://indagium.com/guide/) from docs/USER_GUIDE.md.

    python3 scripts/build_user_guide_page.py <website folder>

Writes guide/index.html and guide/images into that folder, which must already hold the copied site/. The
page is never committed: docs/USER_GUIDE.md is the only text. Fails on a link to a missing heading or file,
also when it is another page of the website that links to the guide.
"""

from __future__ import annotations

import argparse
import html
import re
import shutil
import struct
from pathlib import Path

from markdown_it import MarkdownIt

ROOT = Path(__file__).resolve().parents[1]
GUIDE = ROOT / "docs" / "USER_GUIDE.md"
TEMPLATE = Path(__file__).resolve().parent / "user_guide_page.html"
GITHUB = "https://github.com/indagium/indagium/blob/master/"
SITE = "https://indagium.com/"
# Text for readers on GitHub only, such as where its outline is.
GITHUB_ONLY = re.compile(r"<!-- github-only -->.*?<!-- /github-only -->\n*", re.DOTALL)


def slug(text: str) -> str:
    """The anchor GitHub gives a heading, so links to the guide work in both places."""
    return re.sub(r"[^\w\- ]", "", text.strip().lower()).replace(" ", "-")


def webp_info(path: Path) -> tuple[int, int, bool]:
    """Width, height and whether the picture is animated."""
    data = path.read_bytes()[:64]
    if data[:4] != b"RIFF" or data[8:12] != b"WEBP":
        raise ValueError(f"The guide page only supports WebP pictures: {path}")
    kind = data[12:16]
    if kind == b"VP8X":
        width = int.from_bytes(data[24:27], "little") + 1
        height = int.from_bytes(data[27:30], "little") + 1
        return width, height, bool(data[20] & 0x02)
    if kind == b"VP8L":
        bits = int.from_bytes(data[21:25], "little")
        return (bits & 0x3FFF) + 1, ((bits >> 14) & 0x3FFF) + 1, False
    width, height = struct.unpack("<HH", data[26:30])
    return width & 0x3FFF, height & 0x3FFF, False


class Page:
    def __init__(self, source: str):
        self.tokens = MarkdownIt("commonmark", {"html": True}).enable(["table", "strikethrough"]).parse(source)
        self.anchors: set[str] = set()
        self.sections: list[tuple[int, str, str]] = []
        self.pictures: set[Path] = set()

    def render(self) -> str:
        self._headings()
        for index, token in enumerate(self.tokens):
            if token.type in ("html_block", "html_inline") and re.search(r"\b(href|src)=", token.content):
                raise ValueError(f"Use Markdown for links and pictures, not HTML: {token.content.strip()[:80]}")
            for child in token.children or []:
                if child.type == "link_open":
                    child.attrSet("href", self._link(str(child.attrGet("href"))))
                elif child.type == "image":
                    self._picture(child)
            if token.type == "inline" and [child.type for child in token.children or []] == ["image"]:
                before, after = self.tokens[index - 1], self.tokens[index + 1]
                if before.type == "paragraph_open":
                    before.tag = after.tag = "figure"
        return MarkdownIt("commonmark", {"html": True}).renderer.render(self.tokens, MarkdownIt().options, {})

    def _headings(self) -> None:
        seen: dict[str, int] = {}
        for index, token in enumerate(self.tokens):
            if token.type != "heading_open":
                continue
            children = self.tokens[index + 1].children or []
            text = "".join(child.content for child in children if child.type in ("text", "code_inline"))
            base = slug(text)
            count = seen.get(base, 0)
            seen[base] = count + 1
            anchor = f"{base}-{count}" if count else base
            token.attrSet("id", anchor)
            self.anchors.add(anchor)
            self.sections.append((int(token.tag[1]), anchor, text))

    def _link(self, target: str) -> str:
        if target.startswith("#"):
            if target[1:] not in self.anchors:
                raise ValueError(f"The guide has no heading for {target}")
            return target
        if target.startswith(SITE):
            return "/" + target.removeprefix(SITE)
        if re.match(r"[a-z]+:", target):
            return target
        name, _, anchor = target.partition("#")
        path = (GUIDE.parent / name).resolve()
        if not path.exists():
            raise ValueError(f"The guide links to a missing file: {target}")
        return GITHUB + path.relative_to(ROOT).as_posix() + (f"#{anchor}" if anchor else "")

    def _picture(self, token) -> None:
        path = (GUIDE.parent / str(token.attrGet("src"))).resolve()
        if not path.is_file():
            raise ValueError(f"The guide shows a missing picture: {token.attrGet('src')}")
        if path.is_relative_to(ROOT / "site"):
            source = "/" + path.relative_to(ROOT / "site").as_posix()
        else:
            self.pictures.add(path)
            source = f"/guide/images/{path.name}"
        width, height, animated = webp_info(path)
        token.attrSet("src", source)
        # The size keeps the text from jumping while pictures load late.
        for name, value in (("width", width), ("height", height), ("loading", "lazy"), ("decoding", "async")):
            token.attrSet(name, str(value))
        if animated:
            token.attrSet("data-animated", "")

    def contents(self) -> str:
        """The side panel: sections, subsections and recipes as nested lists."""
        lines, depth = [], 1
        for level, anchor, text in self.sections:
            if not 2 <= level <= 4 or anchor == "contents":
                continue
            level = min(level, depth + 1)
            if level > depth:
                lines.append("<ul>")
            else:
                lines.append("</li>" + "</ul></li>" * (depth - level))
            depth = level
            lines.append(f'<li><a href="#{anchor}">{html.escape(text)}</a>')
        return "".join(lines) + "</li></ul>" * (depth - 1)


def build(site: Path) -> None:
    page = Page(GITHUB_ONLY.sub("", GUIDE.read_text(encoding="utf-8")))
    body = page.render()
    result = TEMPLATE.read_text(encoding="utf-8").replace("{{CONTENTS}}", page.contents()).replace("{{BODY}}", body)
    target = site / "guide"
    if not (target / "guide.css").is_file():
        raise ValueError(f"{site} does not hold a copy of site/")
    for other in sorted(site.rglob("*.html")):
        for anchor in re.findall(r'href="/guide/#([^"]+)"', other.read_text(encoding="utf-8")):
            if anchor not in page.anchors:
                raise ValueError(f"{other.relative_to(site)} links to a missing part of the guide: #{anchor}")
    images = target / "images"
    shutil.rmtree(images, ignore_errors=True)
    images.mkdir()
    for picture in sorted(page.pictures):
        shutil.copy2(picture, images / picture.name)
    (target / "index.html").write_text(result, encoding="utf-8", newline="\n")
    print(f"User guide page: {len(page.sections)} headings, {len(page.pictures)} pictures.")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("site", type=Path, help="folder with a copy of site/, for example _site")
    site = parser.parse_args().site.resolve()
    if site == ROOT / "site":
        parser.error("build into a copy of site/, not into the source folder")
    build(site)


if __name__ == "__main__":
    main()
