#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Pull public anime RSS into a separate SQLite index and serve it on loopback."""

import argparse
from concurrent.futures import Future
from contextlib import closing, contextmanager
from datetime import datetime, timezone
from email.utils import format_datetime, parsedate_to_datetime
from http.client import HTTPException
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from hashlib import sha256
import json
from pathlib import Path
import re
import sqlite3
import ssl
from threading import BoundedSemaphore, Lock
import time
import unicodedata
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from xml.etree import ElementTree as ET


ORIGIN = "https://nyaa.si"
FEED_URL = ORIGIN + "/?page=rss&c=1_2&f=0"
RELAY_URL = "https://r.jina.ai/" + FEED_URL
NAMESPACE = ORIGIN + "/xmlns/nyaa"
CATEGORY = "1_2"
MAX_BYTES = 2_000_000
MAX_ROWS = 100_000
RETENTION = 90 * 86400
STALE_AFTER = 15 * 60
SERVE_FOR = 7 * 86400
RESULT_LIMIT = 40
TITLE_REFRESH = 7 * 86400
FAILURE_COOLDOWN = 90
RELAY_LIMIT = 12
TITLE_RELAY_LIMIT = RELAY_LIMIT - 1
RELAY_TIMEOUT = 9
FEED_ERRORS = (OSError, HTTPException, ET.ParseError, ValueError)
HASH = re.compile(r"[0-9a-f]{40}\Z")
LINK = re.compile(r"https://nyaa\.si/(?:view/([1-9][0-9]{0,11})|download/([1-9][0-9]{0,11})\.torrent)\Z")
ET.register_namespace("nyaa", NAMESPACE)

SCHEMA = """
CREATE TABLE IF NOT EXISTS releases (
    id INTEGER PRIMARY KEY, infohash TEXT NOT NULL UNIQUE, title TEXT NOT NULL,
    nyaa_id INTEGER NOT NULL, published_at INTEGER, seeders INTEGER,
    seen_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS releases_seen ON releases(seen_at DESC, nyaa_id DESC, id DESC);
CREATE TABLE IF NOT EXISTS refresh_state (id INTEGER PRIMARY KEY CHECK(id=1), fetched_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS suppressed (infohash TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS archived_releases (
    infohash TEXT PRIMARY KEY REFERENCES releases(infohash) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS title_refresh (
    title_key TEXT PRIMARY KEY, fetched_at INTEGER, retry_after INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS title_results (
    title_key TEXT REFERENCES title_refresh(title_key) ON DELETE CASCADE,
    infohash TEXT REFERENCES releases(infohash) ON DELETE CASCADE,
    PRIMARY KEY(title_key, infohash)
);
CREATE INDEX IF NOT EXISTS title_results_hash ON title_results(infohash);
CREATE TABLE IF NOT EXISTS relay_requests (started_at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS relay_pause (id INTEGER PRIMARY KEY CHECK(id=1), until REAL NOT NULL);
CREATE VIRTUAL TABLE IF NOT EXISTS release_titles
    USING fts5(title, content='releases', content_rowid='id');
CREATE TRIGGER IF NOT EXISTS releases_insert AFTER INSERT ON releases BEGIN
    INSERT INTO release_titles(rowid, title) VALUES(new.id, new.title);
END;
CREATE TRIGGER IF NOT EXISTS releases_update AFTER UPDATE OF title ON releases
WHEN old.title != new.title BEGIN
    INSERT INTO release_titles(release_titles, rowid, title) VALUES('delete', old.id, old.title);
    INSERT INTO release_titles(rowid, title) VALUES(new.id, new.title);
END;
CREATE TRIGGER IF NOT EXISTS releases_delete AFTER DELETE ON releases BEGIN
    INSERT INTO release_titles(release_titles, rowid, title) VALUES('delete', old.id, old.title);
END;
"""


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, response, code, msg, headers, newurl):
        return None


class SnapshotHTTPServer(ThreadingHTTPServer):
    request_queue_size = 32

    def __init__(self, address, handler):
        self.slots = BoundedSemaphore(16)
        super().__init__(address, handler)

    def process_request(self, request, address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except Exception:
            self.slots.release()
            raise

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self.slots.release()


def fetch_feed(url, *, relay=False, timeout=8):
    headers = {
        "User-Agent": "SNAP-Nyaa-Snapshot/1.0",
        "Accept": "application/rss+xml, application/xml, text/xml",
    }
    content_types = {"application/rss+xml", "application/xml", "text/xml"}
    if relay:
        headers.update({"X-Respond-With": "html", "X-Cache-Tolerance": "0"})
        content_types.add("text/plain")
    request = Request(url, headers=headers)
    deadline = time.monotonic() + timeout
    with build_opener(ProxyHandler({}), NoRedirect()).open(request, timeout=timeout) as response:
        if response.status != 200 or response.headers.get_content_type() not in content_types:
            raise ValueError("Upstream did not return RSS")
        body = bytearray()
        while len(body) <= MAX_BYTES:
            if time.monotonic() >= deadline:
                raise TimeoutError()
            chunk = response.read1(min(65_536, MAX_BYTES + 1 - len(body)))
            if not chunk:
                break
            body.extend(chunk)
        return body


def parse_feed(body, *, allow_empty=False):
    if len(body) > MAX_BYTES:
        raise ValueError("Feed exceeded the size limit")
    text = body.decode("utf-8-sig")
    if re.search(r"<!\s*(DOCTYPE|ENTITY)", text, re.IGNORECASE):
        raise ValueError("XML declarations are unsupported")
    root = ET.fromstring(text)
    channel = root.find("channel") if root.tag == "rss" else None
    if channel is None:
        raise ValueError("Invalid RSS channel")
    items = channel.findall("item")
    if allow_empty and not items:
        return []
    if not 1 <= len(items) <= 200:
        raise ValueError("Unexpected number of upstream items")
    releases = {}
    for item in items:
        namespace = f"{{{NAMESPACE}}}"
        digest = item.findtext(namespace + "infoHash", "").strip().lower()
        title = item.findtext("title", "").strip()[:300]
        link = LINK.fullmatch(item.findtext("link", "").strip())
        if item.findtext(namespace + "categoryId") != CATEGORY or not (HASH.fullmatch(digest) and title and link):
            continue
        seeders = item.findtext(namespace + "seeders", "").strip()
        published = None
        try:
            date = parsedate_to_datetime(item.findtext("pubDate", ""))
            published = int(date.replace(tzinfo=date.tzinfo or timezone.utc).timestamp())
        except (ValueError, OverflowError, OSError):
            pass
        releases.setdefault(digest, (digest, title, int(link[1] or link[2]), published,
                                     int(seeders) if re.fullmatch(r"[0-9]{1,9}", seeders) else None))
    if not releases:
        raise ValueError("Upstream snapshot contained no valid releases")
    return releases.values()


def failure_category(error):
    if isinstance(error, HTTPError):
        return f"http-{error.code}"
    cause = error.reason if isinstance(error, URLError) else error
    if isinstance(cause, ssl.SSLCertVerificationError):
        return "certificate"
    if isinstance(cause, (ssl.SSLEOFError, ConnectionError)):
        return "connection-reset"
    if isinstance(cause, TimeoutError):
        return "timeout"
    if isinstance(cause, ssl.SSLError):
        return "tls"
    if isinstance(cause, (OSError, HTTPException)):
        return "connection"
    return "invalid-rss"


def fetch_releases(path, allow_public_relay):
    for attempt, timeout in enumerate((8, 3), start=1):
        try:
            releases = parse_feed(fetch_feed(FEED_URL, timeout=timeout))
            print(f"Nyaa RSS route=direct attempt={attempt}", flush=True)
            return releases
        except FEED_ERRORS as error:
            category = failure_category(error)
            print(f"Nyaa RSS direct attempt={attempt} failed category={category}", flush=True)
            transient = category in {"connection-reset", "timeout", "connection", "http-408",
                                     "http-502", "http-503", "http-504"}
            if attempt == 1 and transient:
                time.sleep(0.35)
                continue
            if not allow_public_relay or not claim_relay_request(path, title=False):
                raise
            break
    try:
        releases = parse_feed(fetch_feed(RELAY_URL, relay=True, timeout=RELAY_TIMEOUT))
    except FEED_ERRORS as error:
        print(f"Nyaa RSS relay failed category={failure_category(error)}", flush=True)
        record_relay_limit(path, error)
        raise
    print("Nyaa RSS route=jina", flush=True)
    return releases


@contextmanager
def database(path, *, write=False):
    if write:
        path.parent.mkdir(parents=True, exist_ok=True)
    mode = "rwc" if write else "ro"
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=" + mode, uri=True, timeout=3)) as db:
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys=ON")
        if write:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript(SCHEMA)
        with db:
            yield db


def claim_relay_request(path, *, title):
    with database(path, write=True) as db:
        db.execute("BEGIN IMMEDIATE")
        now = time.time()
        paused = db.execute("SELECT until FROM relay_pause WHERE id=1").fetchone()
        if paused and paused[0] > now:
            return False
        db.execute("DELETE FROM relay_requests WHERE started_at <= ?", (now - 60,))
        count = db.execute("SELECT count(*) FROM relay_requests").fetchone()[0]
        if count >= (TITLE_RELAY_LIMIT if title else RELAY_LIMIT):
            return False
        db.execute("INSERT INTO relay_requests VALUES(?)", (now,))
        return True


def record_relay_limit(path, error):
    if isinstance(error, HTTPError) and error.code == 429:
        with database(path, write=True) as db:
            db.execute("INSERT OR REPLACE INTO relay_pause VALUES(1,?)", (time.time() + FAILURE_COOLDOWN,))


def upsert_releases(db, releases, fetched_at):
    db.executemany("""
        INSERT INTO releases(infohash,title,nyaa_id,published_at,seeders,seen_at)
        SELECT ?,?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM suppressed WHERE infohash=?)
        ON CONFLICT(infohash) DO UPDATE SET title=excluded.title, nyaa_id=excluded.nyaa_id,
          published_at=coalesce(excluded.published_at, releases.published_at),
          seeders=excluded.seeders, seen_at=excluded.seen_at
        WHERE excluded.seen_at >= releases.seen_at
    """, ((*row, fetched_at, row[0]) for row in releases))


def save_snapshot(path, releases, fetched_at):
    with database(path, write=True) as db:
        db.execute("BEGIN IMMEDIATE")
        last = db.execute("SELECT fetched_at FROM refresh_state WHERE id=1").fetchone()
        if last and last[0] >= fetched_at:
            return 0
        upsert_releases(db, releases, fetched_at)
        db.execute("""DELETE FROM releases WHERE seen_at < ?
                      AND infohash NOT IN (SELECT infohash FROM archived_releases)""",
                   (fetched_at - RETENTION,))
        db.execute("""DELETE FROM releases WHERE id IN (
            SELECT id FROM releases WHERE infohash NOT IN (SELECT infohash FROM archived_releases)
            ORDER BY seen_at DESC, nyaa_id DESC, id DESC LIMIT -1 OFFSET ?
        )""", (MAX_ROWS,))
        db.execute("INSERT INTO refresh_state VALUES(1,?) ON CONFLICT(id) DO UPDATE SET fetched_at=excluded.fetched_at",
                   (fetched_at,))
    return len(releases)


def suppress(path, infohash):
    if not HASH.fullmatch(infohash):
        raise ValueError("Expected a lowercase v1 infohash")
    with database(path, write=True) as db:
        db.execute("INSERT OR IGNORE INTO suppressed VALUES(?)", (infohash,))
        db.execute("DELETE FROM releases WHERE infohash=?", (infohash,))


def search_expression(query):
    if not 2 <= len(query) <= 160:
        raise ValueError("Expected a title between 2 and 160 characters")
    words = re.findall(r"[^\W_]+", query)
    if not 1 <= len(words) <= 20:
        raise ValueError("Expected between 1 and 20 search terms")
    return " AND ".join(f'"{word}"*' for word in words)


def search_index(path, query=None, *, max_snapshot_age=None):
    expression = search_expression(query) if query is not None else None
    if not path.is_file():
        return None, []
    with database(path) as db:
        db.execute("BEGIN")
        state = db.execute("SELECT fetched_at FROM refresh_state WHERE id=1").fetchone()
        fetched_at = state[0] if state else None
        recent_available = fetched_at is not None and (
            max_snapshot_age is None or time.time() - fetched_at <= max_snapshot_age
        )
        rows = db.execute("""
            SELECT r.* FROM release_titles JOIN releases r ON r.id=release_titles.rowid
            WHERE release_titles MATCH ? AND (? OR r.infohash IN (SELECT infohash FROM archived_releases))
            ORDER BY rank, r.nyaa_id DESC LIMIT ?
        """, (expression, recent_available, RESULT_LIMIT)).fetchall() if expression else []
        return fetched_at, rows


def cached_title(path, key):
    with database(path) as db:
        db.execute("BEGIN")
        state = db.execute("SELECT fetched_at, retry_after FROM title_refresh WHERE title_key=?", (key,)).fetchone()
        rows = db.execute("""
            SELECT r.* FROM title_results t JOIN releases r USING(infohash)
            WHERE t.title_key=? ORDER BY r.nyaa_id DESC
        """, (key,)).fetchall() if state else []
        return (state["fetched_at"], state["retry_after"], rows) if state else (None, 0, rows)


def save_title(path, key, releases, fetched_at):
    with database(path, write=True) as db:
        db.execute("BEGIN IMMEDIATE")
        upsert_releases(db, releases, fetched_at)
        db.execute("""
            INSERT INTO title_refresh VALUES(?,?,0)
            ON CONFLICT(title_key) DO UPDATE SET fetched_at=excluded.fetched_at, retry_after=0
        """, (key, fetched_at))
        db.execute("DELETE FROM title_results WHERE title_key=?", (key,))
        db.executemany("""
            INSERT INTO title_results SELECT ?, infohash FROM releases WHERE infohash=?
        """, ((key, row[0]) for row in releases))
        db.execute("INSERT OR IGNORE INTO archived_releases SELECT infohash FROM title_results WHERE title_key=?", (key,))


class TitleRelayCache:
    def __init__(self, path):
        self.path = path
        self.lock = Lock()
        self.inflight = {}
        self.slots = BoundedSemaphore(3)

    def search(self, query):
        title = " ".join(unicodedata.normalize("NFKC", query).split())
        search_expression(title)
        key = sha256(title.casefold().encode()).hexdigest()
        with self.lock:
            fetched_at, retry_after, rows = cached_title(self.path, key)
            now = time.time()
            if fetched_at is not None and now - fetched_at < TITLE_REFRESH:
                return 200, fetched_at, rows
            if now < retry_after:
                return 503, None, []
            pending = self.inflight.get(key)
            if pending is None:
                if not self.slots.acquire(blocking=False):
                    return 503, None, []
                pending = self.inflight[key] = Future()
                leader = True
            else:
                leader = False
        if not leader:
            try:
                return pending.result(timeout=RELAY_TIMEOUT + 1)
            except TimeoutError:
                return 503, None, []
        result = (503, None, [])
        try:
            result = self.refresh_title(key, title)
            return result
        finally:
            with self.lock:
                pending.set_result(result)
                del self.inflight[key]
                self.slots.release()

    def refresh_title(self, key, title):
        if not claim_relay_request(self.path, title=True):
            return 429, None, []
        try:
            body = fetch_feed(RELAY_URL + "&" + urlencode({"q": title}), relay=True, timeout=RELAY_TIMEOUT)
            releases = parse_feed(body, allow_empty=True)
        except FEED_ERRORS as error:
            print(f"Nyaa title relay failed category={failure_category(error)}", flush=True)
            record_relay_limit(self.path, error)
            status = 429 if isinstance(error, HTTPError) and error.code == 429 else 503
        else:
            if releases:
                save_title(self.path, key, releases, int(time.time()))
                fetched_at, _, rows = cached_title(self.path, key)
                return 200, fetched_at, rows
            status = 200
        with database(self.path, write=True) as db:
            db.execute("""
                INSERT INTO title_refresh(title_key,retry_after) VALUES(?,?)
                ON CONFLICT(title_key) DO UPDATE SET retry_after=excluded.retry_after
            """, (key, int(time.time()) + FAILURE_COOLDOWN))
            db.execute("DELETE FROM title_refresh WHERE fetched_at IS NULL AND retry_after <= ?", (time.time(),))
        return status, None, []


def render_rss(rows):
    root = ET.Element("rss", version="2.0")
    channel = ET.SubElement(root, "channel")
    ET.SubElement(channel, "title").text = "SNAP snapshot of Nyaa"
    ET.SubElement(channel, "link").text = ORIGIN + "/"
    ET.SubElement(channel, "description").text = "Indexed public Nyaa anime releases"
    for row in rows:
        item = ET.SubElement(channel, "item")
        ET.SubElement(item, "title").text = row["title"]
        ET.SubElement(item, "link").text = f"{ORIGIN}/view/{row['nyaa_id']}"
        ET.SubElement(item, f"{{{NAMESPACE}}}infoHash").text = row["infohash"]
        if row["seeders"] is not None:
            ET.SubElement(item, f"{{{NAMESPACE}}}seeders").text = str(row["seeders"])
        if row["published_at"] is not None:
            published = datetime.fromtimestamp(row["published_at"], timezone.utc)
            ET.SubElement(item, "pubDate").text = format_datetime(published, usegmt=True)
    return ET.tostring(root, encoding="utf-8", xml_declaration=True)


def make_server(path, port):
    with database(path, write=True):
        pass  # Additive schema upgrade before serving existing indexes.
    title_cache = TitleRelayCache(path)

    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(5)
            super().setup()

        def log_message(self, *_):
            # Request paths contain search terms.
            pass

        def send_body(self, status, content_type, body, fetched_at=None):
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            if fetched_at is not None:
                stamp = datetime.fromtimestamp(fetched_at, timezone.utc).isoformat()
                self.send_header("X-SNAP-Snapshot-Fetched-At", stamp)
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if len(self.path) > 2500:
                self.send_body(414, "text/plain", b"Request too long")
                return
            try:
                request = urlsplit(self.path)
                if request.path == "/api/nyaa/status" and not request.query:
                    fetched_at, _ = search_index(path)
                    body = json.dumps({"fetchedAt": fetched_at, "stale":
                                       fetched_at is None or time.time() - fetched_at > STALE_AFTER}).encode()
                    self.send_body(200 if fetched_at is not None else 503,
                                   "application/json", body, fetched_at)
                elif request.path in {"/api/nyaa/search", "/api/nyaa/relay"}:
                    params = parse_qs(request.query, keep_blank_values=True, strict_parsing=True,
                                      max_num_fields=1, errors="strict")
                    if list(params) != ["q"]:
                        raise ValueError("Expected one title")
                    query = params["q"][0].strip()
                    if request.path == "/api/nyaa/relay":
                        status, fetched_at, rows = title_cache.search(query)
                        if status == 200:
                            self.send_body(200, "application/rss+xml; charset=utf-8", render_rss(rows), fetched_at)
                        else:
                            self.send_body(status, "text/plain", b"Title relay unavailable")
                        return
                    fetched_at, rows = search_index(path, query, max_snapshot_age=SERVE_FOR)
                    if not rows and (fetched_at is None or time.time() - fetched_at > SERVE_FOR):
                        self.send_body(503, "text/plain", b"Snapshot unavailable")
                    else:
                        self.send_body(200, "application/rss+xml; charset=utf-8", render_rss(rows), fetched_at)
                else:
                    self.send_body(404, "text/plain", b"Not found")
            except ValueError:
                self.send_body(400, "text/plain", b"Invalid request")
            except sqlite3.Error:
                self.send_body(503, "text/plain", b"Snapshot unavailable")

    return SnapshotHTTPServer(("127.0.0.1", port), Handler)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", type=Path, required=True)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("refresh").add_argument("--allow-public-relay", action="store_true")
    listener = commands.add_parser("serve")
    listener.add_argument("--port", type=int, default=8091)
    commands.add_parser("suppress").add_argument("infohash")
    args = parser.parse_args()
    try:
        if args.command == "refresh":
            # Capture the request start so a delayed overlapping poll cannot replace a newer poll.
            fetched_at = int(time.time())
            count = save_snapshot(args.db, fetch_releases(args.db, args.allow_public_relay), fetched_at)
            print(f"Validated {count} release records")
        elif args.command == "serve":
            with make_server(args.db, args.port) as http:
                http.serve_forever()
        else:
            suppress(args.db, args.infohash)
    except HTTPError as error:
        parser.exit(1, f"Snapshot {args.command} failed: upstream HTTP {error.code}\n")
    except (HTTPException, ET.ParseError, ValueError, OSError, sqlite3.Error) as error:
        parser.exit(1, f"Snapshot {args.command} failed: {type(error).__name__}\n")


if __name__ == "__main__":
    main()
