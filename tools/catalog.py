"""Build two independent public fallback lists. Never connect to a playlist-supplied address."""
import os
from http.client import HTTPException
from pathlib import Path
import re
from urllib.parse import urlsplit
from urllib.request import urlopen

UPSTREAMS = {
    "community": "https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.txt",
    "directory": "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/cn.m3u",
}
GROUPS = {"央视", "卫视", "地方", "体育", "新闻", "儿童", "纪录", "数字"}
LIMIT = 2 * 1024 * 1024


def public_hls(url):
    try:
        link = urlsplit(url)
        host = link.hostname or ""
        return (link.scheme in ("http", "https") and not link.query and not link.fragment
                and not link.username and not link.password and "@" not in link.netloc
                and link.port in (None, 80, 443, 8080) and link.path.lower().endswith(".m3u8")
                and re.fullmatch(r"[a-zA-Z0-9-]+(?:[.][a-zA-Z0-9-]+)*[.][A-Za-z]{2,}", host)
                and not host.endswith((".local", ".lan", ".localhost", ".internal", ".home", ".arpa"))
                and len(url) <= 1024 and not re.search(r"[A-Za-z0-9_=-]{80,}", link.path) and not re.search(r"[\s\\$#]", url))
    except ValueError:
        return False


def build(kind, text):
    result = {}
    group = name = ""
    for raw in text.splitlines():
        line = raw.strip()
        if kind == "directory":
            if line.startswith("#EXTINF:"):
                name = line.partition(",")[2].strip()
                continue
            if line.startswith(("#EXTVLCOPT:", "#KODIPROP:")):
                name = ""
            if not line or line.startswith("#"):
                continue
            title, name = name, ""
            url = line
            if "[Geo-blocked]" in title:
                continue
            title = re.sub(r"\s*(?:\(\d+[ip]\)|\[Not 24/7\])", "", title)
            group = "央视" if title.startswith(("CCTV", "CGTN")) else "地方"
        else:
            title, _, url = line.partition(",")
            if url == "#genre#":
                group = title.removesuffix("频道")
                continue
        title = title.strip()
        if (group not in GROUPS or not title or len(title) > 100 or
                any(c in title for c in (",", "#", "支持作者", "://", "更新时间")) or not public_hls(url)):
            continue
        title = re.sub(r"^CCTV[ -]?(\d{1,2})(PLUS|\+)?$", lambda m: "CCTV-" + m[1] +
                       ("+" if m[2] else ""), title, flags=re.I)
        result.setdefault(group, {})[title + "," + url] = None
    return "".join(group + ",#genre#\n" + "\n".join(rows) + "\n" for group, rows in result.items())


def count(text):
    return len({s.partition(",")[0] for s in text.splitlines() if ",http" in s})


def main():
    target = Path(os.environ.get("OUTPUT_DIR", "catalog-out"))
    target.mkdir(exist_ok=True)
    fresh = 0
    for name, address in UPSTREAMS.items():
        path = target / (name + ".txt")
        before = count(path.read_text("utf8")) if path.is_file() else 0
        try:
            with urlopen(address, timeout=20) as response:
                raw = response.read(LIMIT + 1)
            if len(raw) > LIMIT:
                raise ValueError()
            data = build(name, raw.decode("utf-8-sig"))
            size = count(data)
            if size < 10 or size * 2 <= before:
                raise ValueError()
            temporary = path.with_suffix(".tmp")
            temporary.write_text(data, encoding="utf8")
            temporary.replace(path)
            print(name, size, "stations")
            fresh += 1
        except (OSError, ValueError, HTTPException):
            print(name, "not updated, retained", before)
    if not fresh:
        raise SystemExit("No valid updates")


if __name__ == "__main__":
    main()
