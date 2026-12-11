#!/usr/bin/env python3
"""
Close Read daily scan.

Reads the list of sources from the "Internet Reading" Google Sheet
(columns: Writer, Publication/Webpage, Theme/Subject), checks each source for
new posts, and keeps a running list in library/articles.json.

Only links and basic details are stored (title, writer, date, a short
subtitle when the feed gives one, the feed's preview image link). The
articles themselves are never copied; the app opens them live from the site.

Standard library only, so it runs on GitHub with nothing to install.
"""
import csv
import email.utils
import hashlib
import html
import io
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from datetime import datetime, timedelta, timezone

SHEET_ID = os.environ.get("SHEET_ID", "1h1TGftcDfDwfNBx0sXcPUcxX5xsAvphK3D3SL-n6vck")
SHEET_GID = os.environ.get("SHEET_GID", "0")
OUT = os.environ.get("OUT", os.path.join(os.path.dirname(__file__), "..", "library", "articles.json"))
FIRST_DAYS = int(os.environ.get("FIRST_DAYS", "7"))      # how far back a source's first scan goes
LATER_DAYS = int(os.environ.get("LATER_DAYS", "21"))     # ignore anything older than this on later scans
KEEP_DAYS = int(os.environ.get("KEEP_DAYS", "400"))      # drop list entries older than this
UA = "Mozilla/5.0 (Linux; Android 14) CloseReadScanner/1.0 (personal reading list)"

NOW = datetime.now(timezone.utc)


def log(*a):
    print(*a, file=sys.stderr, flush=True)


def get(url, timeout=25, tries=3):
    """Fetches a page. If the site says 'too many requests', waits as long as it asks and tries again."""
    for n in range(tries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "*/*"})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                data = r.read(4_000_000)
                final = r.geturl()
                ctype = r.headers.get("Content-Type", "")
            return data, final, ctype
        except urllib.error.HTTPError as e:
            if e.code in (429, 503) and n < tries - 1:
                wait = e.headers.get("Retry-After", "")
                wait = int(wait) if wait.isdigit() else 15 * (n + 1)
                log(f"    {url}: HTTP {e.code}, waiting {min(wait, 60)}s")
                time.sleep(min(wait, 60))
                continue
            raise


def is_substack(url):
    return urllib.parse.urlparse(url).netloc.lower().endswith(".substack.com")


def http_code(e):
    return f"HTTP {e.code}" if isinstance(e, urllib.error.HTTPError) else type(e).__name__


def read_sources():
    if os.environ.get("SOURCES_CSV"):
        text = open(os.environ["SOURCES_CSV"], encoding="utf-8").read()
    else:
        url = f"https://docs.google.com/spreadsheets/d/{SHEET_ID}/export?format=csv&gid={SHEET_GID}"
        data, final, ctype = get(url)
        text = data.decode("utf-8", "replace")
        if "<html" in text[:500].lower():
            raise SystemExit("The sheet is not readable. In Google Sheets: Share -> General access -> 'Anyone with the link' -> Viewer.")
    rows = list(csv.reader(io.StringIO(text)))
    out = []
    for r in rows[1:]:
        r = (r + ["", "", ""])[:3]
        name, url, theme = (c.strip() for c in r)
        if not url.startswith("http"):
            continue
        out.append({"name": name or urllib.parse.urlparse(url).netloc, "url": url, "theme": theme or "General"})
    return out


def site_root(url):
    p = urllib.parse.urlparse(url)
    return f"{p.scheme}://{p.netloc}"


def strip_tags(s):
    s = re.sub(r"<[^>]+>", " ", s or "")
    return re.sub(r"\s+", " ", html.unescape(s)).strip()


def parse_date(s):
    if not s:
        return None
    s = s.strip()
    try:
        d = email.utils.parsedate_to_datetime(s)
        if d and d.tzinfo is None:
            d = d.replace(tzinfo=timezone.utc)
        return d
    except Exception:
        pass
    try:
        d = datetime.fromisoformat(s.replace("Z", "+00:00"))
        if d.tzinfo is None:
            d = d.replace(tzinfo=timezone.utc)
        return d
    except Exception:
        return None


def local(tag):
    return tag.rsplit("}", 1)[-1] if "}" in tag else tag


def child(el, *names):
    for c in el:
        if local(c.tag) in names:
            return c
    return None


def text_of(el, *names):
    c = child(el, *names)
    return (c.text or "").strip() if c is not None and c.text else ""


def parse_feed(data, base):
    """Returns a list of posts from RSS 2.0 or Atom."""
    try:
        root = ET.fromstring(data)
    except ET.ParseError:
        # some feeds have junk before the XML declaration
        m = re.search(rb"<\?xml|<rss|<feed", data)
        if not m:
            return None
        root = ET.fromstring(data[m.start():])
    kind = local(root.tag)
    posts = []
    if kind == "rss":
        ch = child(root, "channel")
        if ch is None:
            return None
        feed_title = text_of(ch, "title")
        for it in ch:
            if local(it.tag) != "item":
                continue
            link = text_of(it, "link")
            if not link:
                g = text_of(it, "guid")
                link = g if g.startswith("http") else ""
            image = ""
            for c in it:
                t = local(c.tag)
                if t == "enclosure" and (c.get("type", "").startswith("image") or re.search(r"\.(jpe?g|png|webp|gif)", c.get("url", ""), re.I)):
                    image = c.get("url", "")
                elif t in ("content", "thumbnail") and c.get("url") and not image and c.get("medium", "image") == "image":
                    image = c.get("url", "")
            posts.append({
                "title": strip_tags(text_of(it, "title")),
                "link": urllib.parse.urljoin(base, link),
                "date": parse_date(text_of(it, "pubDate", "date")),
                "author": strip_tags(text_of(it, "creator", "author")),
                "summary": strip_tags(text_of(it, "description"))[:220],
                "image": image,
            })
        return {"title": feed_title, "posts": posts}
    if kind == "feed":
        feed_title = text_of(root, "title")
        for en in root:
            if local(en.tag) != "entry":
                continue
            link = ""
            for c in en:
                if local(c.tag) == "link" and c.get("rel", "alternate") == "alternate":
                    link = c.get("href", "")
                    break
            a = child(en, "author")
            posts.append({
                "title": strip_tags(text_of(en, "title")),
                "link": urllib.parse.urljoin(base, link),
                "date": parse_date(text_of(en, "published", "updated")),
                "author": strip_tags(text_of(a, "name")) if a is not None else "",
                "summary": strip_tags(text_of(en, "summary", "subtitle"))[:220],
                "image": "",
            })
        return {"title": feed_title, "posts": posts}
    return None


def discover_feed_links(page_html, base):
    links = []
    for m in re.finditer(r"<link\b[^>]*>", page_html, re.I):
        tag = m.group(0)
        if re.search(r"""type\s*=\s*["']application/(rss|atom)\+xml["']""", tag, re.I):
            h = re.search(r"""href\s*=\s*["']([^"']+)["']""", tag, re.I)
            if h:
                links.append(urllib.parse.urljoin(base, html.unescape(h.group(1))))
    return links


def find_feed(src, known_feed=None):
    """Tries the saved feed, the usual feed addresses, then the page's own feed links."""
    url = src["url"]
    root = site_root(url)
    candidates = []
    if known_feed:
        candidates.append(known_feed)
    if is_substack(url):
        # every Substack's feed is at /feed: ask for that one address only, so Substack gets one request per writer
        data, final, ctype = get(root + "/feed")
        parsed = parse_feed(data, final)
        if parsed and parsed["posts"]:
            return root + "/feed", parsed
        raise ValueError("Substack feed is empty")
    candidates += [root + "/feed", root + "/rss", root + "/feed.xml", root + "/rss.xml", root + "/atom.xml", root + "/index.xml", root + "/feed/"]
    tried = set()
    for c in candidates:
        if c in tried:
            continue
        tried.add(c)
        try:
            data, final, ctype = get(c)
            parsed = parse_feed(data, final)
            if parsed and parsed["posts"]:
                return c, parsed
        except Exception:
            pass
    # discovery from the page and the site's front page
    for page in [url, root + "/"]:
        try:
            data, final, ctype = get(page)
            for f in discover_feed_links(data.decode("utf-8", "replace"), final):
                if f in tried:
                    continue
                tried.add(f)
                try:
                    d2, fin2, _ = get(f)
                    parsed = parse_feed(d2, fin2)
                    if parsed and parsed["posts"]:
                        return f, parsed
                except Exception:
                    pass
        except Exception:
            pass
    return None, None


NAV_WORDS = re.compile(r"/(about|contact|tags?|category|categories|authors?|login|signin|sign-in|subscribe|account|privacy|terms|search|archive|feed|rss|shop|donate|newsletter|podcasts?|events?|jobs|careers|faq|help)([/-]|$)", re.I)


def scan_link_page(src):
    """For sites with no feed: the article links on the source page, newest first as the page lists them.
    paulgraham.com/articles.html style lists use .html essay links; other sites use article-like slugs.
    No dates are available this way."""
    data, final, _ = get(src["url"])
    page = data.decode("utf-8", "replace")
    host = urllib.parse.urlparse(final).netloc
    essay_list = final.rstrip("/").endswith("articles.html")
    posts, seen = [], set()
    for m in re.finditer(r"""<a\b[^>]*href\s*=\s*["']([^"'#]+)["'][^>]*>(.*?)</a>""", page, re.I | re.S):
        href = urllib.parse.urljoin(final, html.unescape(m.group(1)))
        inner = m.group(2)
        card = strip_tags(inner)
        # a link that wraps a whole card (kicker, headline, standfirst, byline): the headline is the title
        hm = re.search(r"<h[1-4]\b[^>]*>(.*?)</h[1-4]>", inner, re.I | re.S)
        title = strip_tags(hm.group(1)) if hm else card
        summary, date = "", None
        if hm and len(card) > len(title):
            summary = card.replace(title, " ", 1).strip(" ·|-")
        if len(title) > 140:
            # no headline tag: keep the first sentence or so
            cut = re.split(r"(?<=[.!?])\s", title, maxsplit=1)[0]
            summary, title = title, (cut if 12 <= len(cut) <= 140 else title[:120].rsplit(" ", 1)[0] + "…")
        dm = re.search(r"\b(\d{1,2} (?:January|February|March|April|May|June|July|August|September|October|November|December) \d{4})\b", card)
        if dm:
            try:
                date = datetime.strptime(dm.group(1), "%d %B %Y").replace(tzinfo=timezone.utc)
            except ValueError:
                date = None
        summary = re.sub(r"\s+", " ", summary)[:220]
        if not hm and dm:
            # "Headline Author Name · 26 November 2026 · 8 min read": keep the headline, drop the byline
            bm = re.match(r"(.+)\s+([A-Z][\w.'’-]+(?: [A-Z][\w.'’-]+){1,2})\s*·\s*" + re.escape(dm.group(1)), title)
            if bm and len(bm.group(1)) >= 12:
                title = bm.group(1).strip()
        p = urllib.parse.urlparse(href)
        if p.netloc != host or not title or len(title) < 3 or href in seen:
            continue
        path = p.path
        if essay_list:
            if not re.search(r"\.html?$", path) or path.endswith(("index.html", "articles.html", "rss.html", "faq.html", "bio.html", "books.html")):
                continue
        else:
            slug = path.rstrip("/").rsplit("/", 1)[-1]
            if path in ("", "/") or NAV_WORDS.search(path) or len(title) < 12 or slug.count("-") < 2:
                continue
        seen.add(href)
        posts.append({"title": title, "link": href, "date": date, "author": "", "summary": summary, "image": ""})
    return posts[:60]


def aid(link):
    norm = re.sub(r"[?#].*$", "", link).rstrip("/").lower().replace("http://", "https://")
    return hashlib.sha1(norm.encode()).hexdigest()[:12]


def main():
    try:
        prev = json.load(open(OUT, encoding="utf-8"))
    except Exception:
        prev = {"articles": [], "sources": []}
    articles = {a["id"]: a for a in prev.get("articles", [])}
    prev_sources = {s["url"]: s for s in prev.get("sources", [])}

    sources = read_sources()
    log(f"{len(sources)} sources")
    out_sources = []
    added = 0
    for src in sources:
        ps = prev_sources.get(src["url"], {})
        first = not ps.get("firstScan")
        # never reach further back than the first scan's window, so old posts don't trickle in later
        first_at = parse_date(ps.get("firstScan")) or NOW
        cutoff = max(first_at - timedelta(days=FIRST_DAYS), NOW - timedelta(days=LATER_DAYS))
        rec = {**src, "feed": ps.get("feed"), "mode": ps.get("mode"), "firstScan": ps.get("firstScan") or NOW.isoformat(timespec="seconds"),
               "status": "ok", "checked": NOW.isoformat(timespec="seconds"), "known": ps.get("known", [])}
        posts, pub_title = [], ""
        if is_substack(src["url"]):
            # Substack refuses GitHub's servers (HTTP 403), so the Close Read app checks these feeds from the phone
            rec.update(mode="phone", status="ok (checked by the phone app)", new=0, known=[])
            out_sources.append(rec)
            continue
        try:
            if rec.get("mode") == "page" or src["url"].rstrip("/").endswith("articles.html"):
                rec["mode"] = "page"
                posts = scan_link_page(src)
                pub_title = "Paul Graham" if "paulgraham" in src["url"] else src["name"]
            else:
                feed, parsed = find_feed(src, rec.get("feed"))
                if not feed:
                    # no feed: watch the page itself for new article links
                    posts = scan_link_page(src)
                    rec["mode"] = "page" if posts else None
                    rec["status"] = "ok (no feed; watching the page)" if posts else "no feed or article links found"
                    pub_title = src["name"]
                    if not posts:
                        log(f"  ! {src['name']}: nothing found")
                else:
                    rec["feed"], rec["mode"] = feed, "feed"
                    posts, pub_title = parsed["posts"], parsed["title"]
        except Exception as e:
            rec["status"] = f"error: {http_code(e)}"
            log(f"  ! {src['name']}: {e}")

        # a post URL given as the source (e.g. .../p/introducing-the-cordon) means "this site"
        n_new = 0
        undated_known = set(rec["known"])
        for i, p in enumerate(posts):
            if not p.get("link") or not p.get("title"):
                continue
            a_id = aid(p["link"])
            old = articles.get(a_id)
            if old and rec.get("mode") == "page" and old.get("source") == src["url"]:
                # tidy titles found by earlier page scans
                old["title"] = p["title"][:300]
                if p.get("summary"):
                    old["summary"] = p["summary"]
                if p.get("date") and not old.get("date"):
                    old["date"] = p["date"].astimezone(timezone.utc).isoformat(timespec="seconds")
            d = p.get("date")
            if d is None:
                # undated list pages: on the first scan take only the newest 3; afterwards, anything not seen before
                if a_id in undated_known:
                    continue
                undated_known.add(a_id)
                if first and i >= 3:
                    continue
                d_iso = None
            else:
                if d < cutoff:
                    continue
                d_iso = d.astimezone(timezone.utc).isoformat(timespec="seconds")
            if a_id in articles:
                continue
            articles[a_id] = {
                "id": a_id,
                "title": p["title"][:300],
                "link": p["link"],
                # the feed's own byline is the most accurate; fall back to the name in the sheet
                "writer": p.get("author") or src["name"],
                "author": p.get("author") or "",
                "publication": pub_title or src["name"],
                "theme": src["theme"],
                "source": src["url"],
                "date": d_iso,
                "found": NOW.isoformat(timespec="seconds"),
                "summary": p.get("summary", ""),
                "image": p.get("image", ""),
            }
            n_new += 1
        rec["known"] = sorted(undated_known)[-500:] if rec.get("mode") == "page" else []
        rec["new"] = n_new
        added += n_new
        log(f"  {src['name']}: {rec['status']}, {len(posts)} in feed, {n_new} new")
        out_sources.append(rec)
        time.sleep(5 if is_substack(src["url"]) else 0.5)

    keep_after = NOW - timedelta(days=KEEP_DAYS)
    kept = [a for a in articles.values() if (parse_date(a.get("date") or a["found"]) or NOW) >= keep_after]
    kept.sort(key=lambda a: a.get("date") or a["found"], reverse=True)
    result = {"generated": NOW.isoformat(timespec="seconds"), "added": added, "sources": out_sources, "articles": kept}
    os.makedirs(os.path.dirname(os.path.abspath(OUT)), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=1)
    log(f"done: {added} new, {len(kept)} in list")


if __name__ == "__main__":
    main()
