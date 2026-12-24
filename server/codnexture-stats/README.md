# Codnexture Anonymous DAU Stats Server

This directory contains the complete, auditable server source code ([server.py](server.py)) behind Codnexture's optional zero-privacy anonymous daily active user (DAU) counter.

> **Scope notice**: Only **Codnexture** (`ENGINE=codex`) sends an optional anonymous DAU ping, and users can disable it anytime under **Settings → General → 允许发送匿名日活统计** (which immediately deletes the local random UUID). **HachiNeo** (`ENGINE=agy`) contains zero telemetry and never contacts this endpoint.

## Privacy Guarantees (Auditable in [server.py](server.py))

- **Zero IP persistence**: Client IPs are never written to disk or logs (`log_message` is a no-op). In-memory rate limiting hashes the IP with a process-ephemeral random 32-byte key that disappears on restart.
- **Zero hardware or account identifiers**: The client sends only a locally generated random `UUID`, `app_version`, and `os_api` (`Build.VERSION.SDK_INT`) — at most once per calendar day (UTC+8).
- **Daily ephemeral salt**: Deduplication computes `HMAC-SHA256(daily_salt, anon_id)[:24]`. After midnight (UTC+8), both yesterday's `daily_seen` rows and yesterday's salt are physically deleted from SQLite.
- **Aggregate-only retention**: Long-term tables store only daily totals (`dau`, `pings`), daily version breakdown, and daily Android API level breakdown.

## HTTP Protocol

- `GET /cnx-stats/v1/health` → `200 {"ok":true,"service":"codnexture-stats","privacy":"anonymous-dau-only,no-ip-stored,daily-ephemeral-salt"}`
- `POST /cnx-stats/v1/ping` (`Content-Type: application/json`, body ≤ 512 bytes):
  ```json
  {
    "anon_id": "550e8400-e29b-41d4-a716-446655440000",
    "app_version": "0.4.2",
    "os_api": 35
  }
  ```
  Returns `200 {"ok":true}` (or `400`/`429` on invalid/rate-limited requests; the client ignores all errors silently).
- `GET /internal/summary` → loopback-only (`127.0.0.1` / `::1`, rejected if `X-Real-IP` or `X-Forwarded-For` is present).

## Self-Hosting

```bash
CNX_STATS_HOST=127.0.0.1 \
CNX_STATS_PORT=7868 \
CNX_STATS_STATE_DIR=/var/lib/codnexture-stats \
python3 server/codnexture-stats/server.py
```

Place behind a TLS reverse proxy (Nginx/Caddy) with `access_log off;` forwarding only `/cnx-stats/v1/ping` and `/cnx-stats/v1/health`.

## License

Licensed under **GNU AGPL-3.0** — see [LICENSE](../../LICENSE).
