"""SQLite 状态库：已抓页面（ETag/哈希/状态）+ 待抓队列（frontier），支撑增量与断点续跑。"""

from __future__ import annotations

import sqlite3
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

_SCHEMA = """
CREATE TABLE IF NOT EXISTS pages(
    url TEXT PRIMARY KEY,
    etag TEXT,
    last_modified TEXT,
    content_hash TEXT,
    status TEXT NOT NULL,          -- FETCHED / SKIPPED_UNCHANGED / FAILED
    fail_reason TEXT,
    render TEXT,                   -- static / js
    depth INTEGER,
    file TEXT,
    fetched_at TEXT
);
CREATE TABLE IF NOT EXISTS frontier(
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    url TEXT UNIQUE NOT NULL,
    depth INTEGER NOT NULL,
    discovered_from TEXT
);
"""


@dataclass
class PageRow:
    url: str
    etag: str | None
    last_modified: str | None
    content_hash: str | None
    status: str
    fail_reason: str | None
    file: str | None = None


class State:
    def __init__(self, db_path: Path):
        self._conn = sqlite3.connect(str(db_path))
        self._conn.executescript(_SCHEMA)
        self._conn.commit()

    def close(self) -> None:
        self._conn.close()

    # ---------- frontier ----------

    def enqueue(self, url: str, depth: int, discovered_from: str | None) -> bool:
        """入队（已存在则忽略）。返回是否新入队。"""
        cur = self._conn.execute(
            "INSERT OR IGNORE INTO frontier(url, depth, discovered_from) VALUES(?,?,?)",
            (url, depth, discovered_from),
        )
        self._conn.commit()
        return cur.rowcount > 0

    def dequeue(self) -> tuple[str, int] | None:
        row = self._conn.execute(
            "SELECT url, depth FROM frontier ORDER BY seq LIMIT 1"
        ).fetchone()
        if row is None:
            return None
        self._conn.execute("DELETE FROM frontier WHERE url = ?", (row[0],))
        self._conn.commit()
        return row[0], row[1]

    def frontier_size(self) -> int:
        return self._conn.execute("SELECT COUNT(*) FROM frontier").fetchone()[0]

    # ---------- pages ----------

    def page(self, url: str) -> PageRow | None:
        row = self._conn.execute(
            "SELECT url, etag, last_modified, content_hash, status, fail_reason, file FROM pages WHERE url = ?",
            (url,),
        ).fetchone()
        return PageRow(*row) if row else None

    def known(self, url: str) -> bool:
        return self._conn.execute(
            "SELECT 1 FROM pages WHERE url = ?", (url,)
        ).fetchone() is not None

    def record_fetched(self, url: str, *, etag: str | None, last_modified: str | None,
                       content_hash: str, render: str, depth: int, file: str) -> None:
        self._upsert(url, etag, last_modified, content_hash,
                     "FETCHED", None, render, depth, file)

    def record_skipped(self, url: str, *, render: str, depth: int, file: str | None) -> None:
        row = self.page(url)
        self._upsert(url, row.etag if row else None,
                     row.last_modified if row else None,
                     row.content_hash if row else None,
                     "SKIPPED_UNCHANGED", None, render, depth, file)

    def record_failed(self, url: str, *, reason: str, depth: int) -> None:
        row = self.page(url)
        self._upsert(url, row.etag if row else None,
                     row.last_modified if row else None,
                     row.content_hash if row else None,
                     "FAILED", reason[:480], None, depth, None)

    def _upsert(self, url, etag, last_modified, content_hash, status,
                fail_reason, render, depth, file) -> None:
        now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        self._conn.execute(
            """INSERT INTO pages(url, etag, last_modified, content_hash, status,
                                 fail_reason, render, depth, file, fetched_at)
               VALUES(?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(url) DO UPDATE SET
                 etag=excluded.etag, last_modified=excluded.last_modified,
                 content_hash=excluded.content_hash, status=excluded.status,
                 fail_reason=excluded.fail_reason, render=excluded.render,
                 depth=excluded.depth, file=excluded.file, fetched_at=excluded.fetched_at""",
            (url, etag, last_modified, content_hash, status,
             fail_reason, render, depth, file, now),
        )
        self._conn.commit()

    def counts(self) -> dict[str, int]:
        rows = self._conn.execute(
            "SELECT status, COUNT(*) FROM pages GROUP BY status"
        ).fetchall()
        result = {"FETCHED": 0, "SKIPPED_UNCHANGED": 0, "FAILED": 0}
        for status, n in rows:
            result[status] = n
        return result

    def failures(self) -> list[tuple[str, str]]:
        return self._conn.execute(
            "SELECT url, fail_reason FROM pages WHERE status = 'FAILED' ORDER BY url"
        ).fetchall()

    def clear_all(self) -> None:
        self._conn.executescript("DELETE FROM pages; DELETE FROM frontier;")
        self._conn.commit()
