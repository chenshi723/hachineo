#!/usr/bin/env python3
"""
Codnexture Open-Source Anonymous DAU Telemetry Server
Privacy-first design:
  - Stores NO IP addresses on disk or in logs.
  - Stores NO raw client IDs, hardware IDs, device models, or accounts.
  - Uses a daily-rotated ephemeral salt to deduplicate daily active users;
    all per-day salted hashes and yesterday salt are physically purged after midnight (UTC+8).
  - Permanently retains ONLY aggregate daily counts (DAU, ping count, version & Android API breakdown).
"""

import collections
import concurrent.futures
import datetime
import hashlib
import hmac
import http.server
import json
import os
import pathlib
import re
import secrets
import signal
import sqlite3
import sys
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

HOST = os.environ.get("CNX_STATS_HOST", "127.0.0.1")
PORT = int(os.environ.get("CNX_STATS_PORT", "7868"))
STATE_DIR = pathlib.Path(os.environ.get("CNX_STATS_STATE_DIR", "/var/lib/codnexture-stats"))
DB_PATH = STATE_DIR / "stats.db"
TZ_UTC8 = datetime.timezone(datetime.timedelta(hours=8))

MAX_BODY_BYTES = 512
MAX_WORKERS = 16
MAX_VERSIONS_PER_DAY = 64
MAX_DAILY_UNIQUE = 200000

RE_ANON_ID = re.compile(r"^[A-Za-z0-9_-]{16,64}$")
RE_VERSION = re.compile(r"^[0-9A-Za-z._-]{1,32}$")

ANDROID_API_NAMES = {
    26: "Android 8.0",
    27: "Android 8.1",
    28: "Android 9",
    29: "Android 10",
    30: "Android 11",
    31: "Android 12",
    32: "Android 12L",
    33: "Android 13",
    34: "Android 14",
    35: "Android 15",
    36: "Android 16",
    37: "Android 17",
}


def today_str_utc8(now_ts: Optional[float] = None) -> str:
    dt = datetime.datetime.fromtimestamp(now_ts if now_ts is not None else time.time(), TZ_UTC8)
    return dt.strftime("%Y-%m-%d")


def format_api_label(api_str: str) -> str:
    try:
        n = int(api_str)
        name = ANDROID_API_NAMES.get(n)
        return f"{name} (API {n})" if name else f"API {n}"
    except ValueError:
        return api_str


def connect_db(readonly: bool = False) -> sqlite3.Connection:
    if readonly:
        uri = f"file:{DB_PATH}?mode=ro"
        conn = sqlite3.connect(uri, uri=True, timeout=5.0, isolation_level=None)
    else:
        STATE_DIR.mkdir(mode=0o700, parents=True, exist_ok=True)
        conn = sqlite3.connect(str(DB_PATH), timeout=10.0, isolation_level=None)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA busy_timeout=5000")
    if not readonly:
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA synchronous=NORMAL")
        conn.execute("PRAGMA auto_vacuum=INCREMENTAL")
    return conn


def init_db() -> None:
    os.umask(0o077)
    conn = connect_db(readonly=False)
    try:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS ephemeral_day_salt (
                day TEXT PRIMARY KEY,
                salt_hex TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS daily_seen (
                day TEXT NOT NULL,
                token TEXT NOT NULL,
                app_version TEXT NOT NULL,
                os_api TEXT NOT NULL DEFAULT '',
                last_ping_ts INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (day, token)
            );
            CREATE TABLE IF NOT EXISTS daily_totals (
                day TEXT PRIMARY KEY,
                dau INTEGER NOT NULL DEFAULT 0,
                pings INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS daily_versions (
                day TEXT NOT NULL,
                app_version TEXT NOT NULL,
                dau INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (day, app_version)
            );
            CREATE TABLE IF NOT EXISTS daily_os_api (
                day TEXT NOT NULL,
                os_api TEXT NOT NULL,
                dau INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (day, os_api)
            );
            """
        )
        if DB_PATH.exists():
            os.chmod(DB_PATH, 0o600)
    finally:
        conn.close()


class EphemeralRateLimiter:
    """In-memory bounded rate limiter using process-ephemeral HMAC of IP (zero IP persistence)."""

    def __init__(self, max_keys: int = 8192) -> None:
        self._lock = threading.Lock()
        self._hmac_key = secrets.token_bytes(32)
        self._max_keys = max_keys
        self._inflight: Dict[str, int] = {}
        self._minute_hits: "collections.OrderedDict[str, collections.deque]" = collections.OrderedDict()
        self._daily_new_ids: "collections.OrderedDict[str, Tuple[str, int]]" = collections.OrderedDict()

    def _ip_token(self, raw_ip: str) -> str:
        return hmac.new(self._hmac_key, raw_ip.encode("utf-8", "ignore"), hashlib.sha256).hexdigest()[:16]

    def _evict(self, od: "collections.OrderedDict") -> None:
        while len(od) > self._max_keys:
            od.popitem(last=False)

    def acquire_inflight(self, raw_ip: str, limit: int = 4) -> Tuple[bool, str]:
        tok = self._ip_token(raw_ip)
        with self._lock:
            cur = self._inflight.get(tok, 0)
            if cur >= limit:
                return False, tok
            self._inflight[tok] = cur + 1
            return True, tok

    def release_inflight(self, tok: str) -> None:
        with self._lock:
            cur = self._inflight.get(tok, 0)
            if cur <= 1:
                self._inflight.pop(tok, None)
            else:
                self._inflight[tok] = cur - 1

    def allow_request(self, tok: str, limit: int = 12, window_sec: float = 60.0) -> bool:
        now = time.monotonic()
        with self._lock:
            q = self._minute_hits.get(tok)
            if q is None:
                q = collections.deque()
                self._minute_hits[tok] = q
                self._evict(self._minute_hits)
            else:
                self._minute_hits.move_to_end(tok)
            cutoff = now - window_sec
            while q and q[0] <= cutoff:
                q.popleft()
            if len(q) >= limit:
                return False
            q.append(now)
            return True

    def allow_new_unique_today(self, tok: str, day: str, max_new_per_ip_day: int = 200) -> bool:
        """Caps brand-new anonymous IDs per NAT IP per day (generous for campus/office NAT, blocks spam loops)."""
        with self._lock:
            rec = self._daily_new_ids.get(tok)
            if rec is None or rec[0] != day:
                self._daily_new_ids[tok] = (day, 1)
                self._daily_new_ids.move_to_end(tok)
                self._evict(self._daily_new_ids)
                return True
            if rec[1] >= max_new_per_ip_day:
                return False
            self._daily_new_ids[tok] = (day, rec[1] + 1)
            self._daily_new_ids.move_to_end(tok)
            return True


class StatsEngine:
    def __init__(self) -> None:
        self._write_lock = threading.Lock()
        self.limiter = EphemeralRateLimiter()
        self._last_purged_day: str = ""

    def _get_or_rotate_salt(self, conn: sqlite3.Connection, day: str) -> bytes:
        if self._last_purged_day != day:
            conn.execute("DELETE FROM daily_seen WHERE day < ?", (day,))
            conn.execute("DELETE FROM ephemeral_day_salt WHERE day < ?", (day,))
            self._last_purged_day = day

        row = conn.execute("SELECT salt_hex FROM ephemeral_day_salt WHERE day = ?", (day,)).fetchone()
        if row:
            return bytes.fromhex(row["salt_hex"])
        salt = secrets.token_bytes(32)
        conn.execute(
            "INSERT INTO ephemeral_day_salt(day, salt_hex) VALUES(?, ?) ON CONFLICT(day) DO NOTHING",
            (day, salt.hex()),
        )
        row2 = conn.execute("SELECT salt_hex FROM ephemeral_day_salt WHERE day = ?", (day,)).fetchone()
        return bytes.fromhex(row2["salt_hex"])

    def record_ping(
        self, ip_tok: str, anon_id: str, app_version: str, os_api: str
    ) -> Tuple[int, Dict[str, Any]]:
        now_ts = int(time.time())
        day = today_str_utc8(now_ts)

        with self._write_lock:
            conn = connect_db(readonly=False)
            purged_old = False
            try:
                conn.execute("BEGIN IMMEDIATE")
                need_vacuum = self._last_purged_day != "" and self._last_purged_day != day
                salt = self._get_or_rotate_salt(conn, day)
                token = hmac.new(salt, anon_id.encode("utf-8"), hashlib.sha256).hexdigest()[:24]

                existing = conn.execute(
                    "SELECT app_version, os_api, last_ping_ts FROM daily_seen WHERE day=? AND token=?",
                    (day, token),
                ).fetchone()

                if existing is None:
                    if not self.limiter.allow_new_unique_today(ip_tok, day, max_new_per_ip_day=200):
                        conn.execute("ROLLBACK")
                        return 429, {"ok": False, "error": "rate_limited"}

                    tot_row = conn.execute("SELECT dau FROM daily_totals WHERE day=?", (day,)).fetchone()
                    if tot_row and int(tot_row["dau"]) >= MAX_DAILY_UNIQUE:
                        conn.execute("ROLLBACK")
                        return 200, {"ok": True}

                    ver_to_store = app_version
                    ver_exists = conn.execute(
                        "SELECT 1 FROM daily_versions WHERE day=? AND app_version=?",
                        (day, app_version),
                    ).fetchone()
                    if not ver_exists:
                        vcnt = conn.execute(
                            "SELECT COUNT(*) AS c FROM daily_versions WHERE day=?",
                            (day,),
                        ).fetchone()["c"]
                        if int(vcnt) >= MAX_VERSIONS_PER_DAY:
                            ver_to_store = "other"

                    conn.execute(
                        "INSERT INTO daily_seen(day, token, app_version, os_api, last_ping_ts) VALUES(?,?,?,?,?)",
                        (day, token, ver_to_store, os_api, now_ts),
                    )
                    conn.execute(
                        """INSERT INTO daily_totals(day, dau, pings) VALUES(?, 1, 1)
                           ON CONFLICT(day) DO UPDATE SET dau = dau + 1, pings = pings + 1""",
                        (day,),
                    )
                    conn.execute(
                        """INSERT INTO daily_versions(day, app_version, dau) VALUES(?, ?, 1)
                           ON CONFLICT(day, app_version) DO UPDATE SET dau = dau + 1""",
                        (day, ver_to_store),
                    )
                    if os_api:
                        conn.execute(
                            """INSERT INTO daily_os_api(day, os_api, dau) VALUES(?, ?, 1)
                               ON CONFLICT(day, os_api) DO UPDATE SET dau = dau + 1""",
                            (day, os_api),
                        )
                else:
                    old_ver = existing["app_version"]
                    old_api = existing["os_api"]
                    last_ts = int(existing["last_ping_ts"] or 0)

                    if now_ts - last_ts >= 3600:
                        conn.execute(
                            "UPDATE daily_totals SET pings = pings + 1 WHERE day=?",
                            (day,),
                        )
                        conn.execute(
                            "UPDATE daily_seen SET last_ping_ts=? WHERE day=? AND token=?",
                            (now_ts, day, token),
                        )

                    if app_version != old_ver:
                        ver_to_store = app_version
                        ver_exists = conn.execute(
                            "SELECT 1 FROM daily_versions WHERE day=? AND app_version=?",
                            (day, app_version),
                        ).fetchone()
                        if not ver_exists:
                            vcnt = conn.execute(
                                "SELECT COUNT(*) AS c FROM daily_versions WHERE day=?",
                                (day,),
                            ).fetchone()["c"]
                            if int(vcnt) >= MAX_VERSIONS_PER_DAY:
                                ver_to_store = "other"
                        if ver_to_store != old_ver:
                            conn.execute(
                                "UPDATE daily_versions SET dau = MAX(0, dau - 1) WHERE day=? AND app_version=?",
                                (day, old_ver),
                            )
                            conn.execute(
                                "DELETE FROM daily_versions WHERE day=? AND app_version=? AND dau <= 0",
                                (day, old_ver),
                            )
                            conn.execute(
                                """INSERT INTO daily_versions(day, app_version, dau) VALUES(?, ?, 1)
                                   ON CONFLICT(day, app_version) DO UPDATE SET dau = dau + 1""",
                                (day, ver_to_store),
                            )
                            conn.execute(
                                "UPDATE daily_seen SET app_version=? WHERE day=? AND token=?",
                                (ver_to_store, day, token),
                            )

                    if os_api and os_api != old_api:
                        if old_api:
                            conn.execute(
                                "UPDATE daily_os_api SET dau = MAX(0, dau - 1) WHERE day=? AND os_api=?",
                                (day, old_api),
                            )
                            conn.execute(
                                "DELETE FROM daily_os_api WHERE day=? AND os_api=? AND dau <= 0",
                                (day, old_api),
                            )
                        conn.execute(
                            """INSERT INTO daily_os_api(day, os_api, dau) VALUES(?, ?, 1)
                               ON CONFLICT(day, os_api) DO UPDATE SET dau = dau + 1""",
                            (day, os_api),
                        )
                        conn.execute(
                            "UPDATE daily_seen SET os_api=? WHERE day=? AND token=?",
                            (os_api, day, token),
                        )

                conn.execute("COMMIT")
                purged_old = need_vacuum
            except Exception:
                try:
                    conn.execute("ROLLBACK")
                except Exception:
                    pass
                raise
            finally:
                if purged_old:
                    try:
                        conn.execute("PRAGMA incremental_vacuum(200)")
                    except Exception:
                        pass
                conn.close()

        return 200, {"ok": True}

    def get_summary(self, days: int = 14) -> Dict[str, Any]:
        days = max(7, min(90, days))
        now_dt = datetime.datetime.now(TZ_UTC8)
        today = now_dt.strftime("%Y-%m-%d")
        yesterday = (now_dt - datetime.timedelta(days=1)).strftime("%Y-%m-%d")
        day_keys = [(now_dt - datetime.timedelta(days=i)).strftime("%Y-%m-%d") for i in range(days - 1, -1, -1)]
        d30_start = (now_dt - datetime.timedelta(days=29)).strftime("%Y-%m-%d")

        conn = connect_db(readonly=True)
        try:
            tot_map: Dict[str, Tuple[int, int]] = {}
            for r in conn.execute(
                "SELECT day, dau, pings FROM daily_totals WHERE day >= ? ORDER BY day ASC",
                (min(day_keys[0], d30_start),),
            ):
                tot_map[r["day"]] = (int(r["dau"]), int(r["pings"]))

            today_dau, today_pings = tot_map.get(today, (0, 0))
            yest_dau, yest_pings = tot_map.get(yesterday, (0, 0))

            last7_keys = [(now_dt - datetime.timedelta(days=i)).strftime("%Y-%m-%d") for i in range(6, -1, -1)]
            last7_active_vals = [tot_map[d][0] for d in last7_keys if d in tot_map]
            avg_7d = round(sum(last7_active_vals) / len(last7_active_vals), 1) if last7_active_vals else 0.0

            last30_vals = [v[0] for d, v in tot_map.items() if d >= d30_start]
            peak_30d = max(last30_vals) if last30_vals else 0

            total_days = int(conn.execute("SELECT COUNT(*) AS c FROM daily_totals WHERE dau > 0").fetchone()["c"])

            series = []
            for d in day_keys:
                dau, pings = tot_map.get(d, (0, 0))
                series.append({"day": d, "label": d[5:], "dau": dau, "pings": pings})

            ver_day = today
            ver_rows = conn.execute(
                "SELECT app_version, dau FROM daily_versions WHERE day=? AND dau > 0 ORDER BY dau DESC, app_version DESC",
                (today,),
            ).fetchall()
            if not ver_rows:
                last_vday_row = conn.execute(
                    "SELECT MAX(day) AS d FROM daily_versions WHERE dau > 0"
                ).fetchone()
                if last_vday_row and last_vday_row["d"]:
                    ver_day = last_vday_row["d"]
                    ver_rows = conn.execute(
                        "SELECT app_version, dau FROM daily_versions WHERE day=? AND dau > 0 ORDER BY dau DESC, app_version DESC",
                        (ver_day,),
                    ).fetchall()
            versions = [[r["app_version"], int(r["dau"])] for r in ver_rows]

            api_day = today
            api_rows = conn.execute(
                "SELECT os_api, dau FROM daily_os_api WHERE day=? AND dau > 0 ORDER BY dau DESC, CAST(os_api AS INTEGER) DESC",
                (today,),
            ).fetchall()
            if not api_rows:
                last_aday_row = conn.execute(
                    "SELECT MAX(day) AS d FROM daily_os_api WHERE dau > 0"
                ).fetchone()
                if last_aday_row and last_aday_row["d"]:
                    api_day = last_aday_row["d"]
                    api_rows = conn.execute(
                        "SELECT os_api, dau FROM daily_os_api WHERE day=? AND dau > 0 ORDER BY dau DESC, CAST(os_api AS INTEGER) DESC",
                        (api_day,),
                    ).fetchall()
            os_apis = [[format_api_label(r["os_api"]), int(r["dau"])] for r in api_rows]

            return {
                "ok": True,
                "privacy_mode": "anonymous-dau-only",
                "today": today,
                "today_dau": today_dau,
                "today_pings": today_pings,
                "yesterday_dau": yest_dau,
                "yesterday_pings": yest_pings,
                "avg_7d_dau": avg_7d,
                "peak_30d_dau": peak_30d,
                "total_days_tracked": total_days,
                "daily_series": series,
                "version_day": ver_day,
                "versions": versions,
                "os_api_day": api_day,
                "os_apis": os_apis,
            }
        finally:
            conn.close()


ENGINE = StatsEngine()


class StatsHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "cnx-stats"
    sys_version = ""

    def log_message(self, format: str, *args: Any) -> None:
        # Privacy guarantee: never log client IPs or request paths to journald/files.
        return

    def _client_ip_for_ratelimit_only(self) -> str:
        xrip = self.headers.get("X-Real-IP", "").strip()
        if xrip and self.client_address[0] in ("127.0.0.1", "::1"):
            return xrip
        return self.client_address[0]

    def _send_json(self, code: int, payload: Dict[str, Any]) -> None:
        raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:
        path = self.path.split("?", 1)[0]

        if path == "/cnx-stats/v1/health":
            self._send_json(
                200,
                {
                    "ok": True,
                    "service": "codnexture-stats",
                    "privacy": "anonymous-dau-only,no-ip-stored,daily-ephemeral-salt",
                },
            )
            return

        if path == "/internal/summary":
            if (
                self.client_address[0] not in ("127.0.0.1", "::1")
                or self.headers.get("X-Real-IP")
                or self.headers.get("X-Forwarded-For")
            ):
                self._send_json(403, {"ok": False, "error": "forbidden"})
                return
            try:
                self._send_json(200, ENGINE.get_summary(days=14))
            except Exception:
                self._send_json(500, {"ok": False, "error": "internal_error"})
            return

        self._send_json(404, {"ok": False, "error": "not_found"})

    def do_POST(self) -> None:
        path = self.path.split("?", 1)[0]
        if path != "/cnx-stats/v1/ping":
            self._send_json(404, {"ok": False, "error": "not_found"})
            return

        raw_ip = self._client_ip_for_ratelimit_only()
        ok_inf, ip_tok = ENGINE.limiter.acquire_inflight(raw_ip, limit=16)
        if not ok_inf:
            self._send_json(429, {"ok": False, "error": "rate_limited"})
            return

        try:
            if not ENGINE.limiter.allow_request(ip_tok, limit=60, window_sec=60.0):
                self._send_json(429, {"ok": False, "error": "rate_limited"})
                return

            try:
                clen = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                self._send_json(400, {"ok": False, "error": "invalid_payload"})
                return
            if clen <= 0 or clen > MAX_BODY_BYTES:
                self._send_json(400, {"ok": False, "error": "invalid_payload"})
                return

            raw = self.rfile.read(clen)
            try:
                body = json.loads(raw.decode("utf-8"))
            except Exception:
                self._send_json(400, {"ok": False, "error": "invalid_payload"})
                return
            if not isinstance(body, dict):
                self._send_json(400, {"ok": False, "error": "invalid_payload"})
                return

            anon_id = str(body.get("anon_id", "")).strip()
            app_version = str(body.get("app_version", "")).strip()
            if not RE_ANON_ID.match(anon_id) or not RE_VERSION.match(app_version):
                self._send_json(400, {"ok": False, "error": "invalid_payload"})
                return

            os_api_raw = body.get("os_api", None)
            os_api = ""
            if os_api_raw is not None and os_api_raw != "":
                try:
                    api_num = int(os_api_raw)
                    if 21 <= api_num <= 50:
                        os_api = str(api_num)
                except (ValueError, TypeError):
                    pass

            code, resp = ENGINE.record_ping(ip_tok, anon_id, app_version, os_api)
            self._send_json(code, resp)
        except Exception:
            self._send_json(500, {"ok": False, "error": "internal_error"})
        finally:
            ENGINE.limiter.release_inflight(ip_tok)


class BoundedPoolHTTPServer(http.server.HTTPServer):
    allow_reuse_address = True
    request_queue_size = 64

    def __init__(self, addr: Tuple[str, int], handler_cls: type) -> None:
        super().__init__(addr, handler_cls)
        self._pool = concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS)

    def process_request(self, request, client_address) -> None:
        request.settimeout(5.0)
        self._pool.submit(self._handle_worker, request, client_address)

    def _handle_worker(self, request, client_address) -> None:
        try:
            self.finish_request(request, client_address)
        except Exception:
            pass
        finally:
            self.shutdown_request(request)

    def server_close(self) -> None:
        super().server_close()
        self._pool.shutdown(wait=False)


def main() -> None:
    if len(sys.argv) > 1 and sys.argv[1] == "--summary":
        print(json.dumps(ENGINE.get_summary(days=14), ensure_ascii=False, indent=2))
        return

    init_db()
    srv = BoundedPoolHTTPServer((HOST, PORT), StatsHandler)

    def _stop(_sig, _frame):
        threading.Thread(target=srv.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGINT, _stop)
    print(f"codnexture-stats listening on {HOST}:{PORT} (anonymous-dau-only)", flush=True)
    try:
        srv.serve_forever()
    finally:
        srv.server_close()


if __name__ == "__main__":
    main()
