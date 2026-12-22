# Built-in Work Island (Live Status)

**English** · [简体中文](work-island.zh-CN.md)

Display real-time Antigravity task progress from HachiNeo directly on the Android system **Live Updates / Dynamic Island pill (Android 16+ Live Updates)**, with automatic fallback to an in-place persistent progress notification on older Android versions or when the promoted-notification permission is not granted.

- **While working**: Shows the active action in real time (preparing / thinking / searching / reading files / editing files / running commands / subagents / background tasks / checklist progress / waiting for your confirmation…) alongside a live elapsed timer.
- **Action-specific icons & progress ring**: 10 full-bleed high-contrast pure-white vector icons switch automatically by action. In Settings you can switch between **Action icons** (default), **Progress ring** (dynamically draws a pure-white progress ring when checklist progress is available), or **Classic star**.
- **Expanded colorful card**: Expanding the pill displays a colorful status icon, a segmented progress bar with milestone nodes, and quick actions (*Return to chat* / *Review*).
- **Checklist progress**: Automatically tracks `update_steps` and ACP `tasks`, updating steadily within the active turn.
- **When done**: Displays *"Task complete"* + elapsed duration and auto-dismisses after 8 seconds, with automatic deduplication against the completion alert in the notification shade.
- **Tap the notification card**: Jumps straight back to the corresponding conversation (including newly created sessions).

---

## Two-tier automatic adaptation (works across OEMs with no companion app or overlay permission)

| Tier | Supported OS | Implementation | Notes |
|---|---|---|---|
| **1. System Live Updates / Island** | **Android 16+ (API ≥ 36)** (Honor MagicOS Capsule, OPPO/OnePlus ColorOS Fluid Cloud, Xiaomi HyperOS 3+ Super Island, Pixel / OneUI Live Updates, etc.) | Standard `POST_PROMOTED_NOTIFICATIONS` + `Notification.ProgressStyle` + `setRequestPromotedOngoing(true)` + compact `setShortCriticalText` + 10 action-specific pure-white vector icons / dynamic progress ring + expanded colorful card icon and quick-action buttons | Zero vendor allowlists, zero private protocols, zero overlay permission; isolated reflection keeps compatibility with `compileSdk 35` and Android 17 (API 37); Settings offers a one-tap shortcut to the system authorization page when ungranted |
| **2. In-place progress notification** | All Android versions | A single silent ongoing progress notification | Zero extra permissions required |

---

## Enabling & testing

1. Open **Settings → Device & permissions → Work Island (Live status)** and turn on the master toggle.
2. On **Android 16+**, keep **System Live Updates / Island** enabled and choose **Action icons**, **Progress ring**, or **Classic star** under **Island icon** as desired; if the status reads *"Permission needed"*, tap **Allow Live Notifications** to open the system toggle.
3. Tap **Preview 10s** and switch back to your home screen to preview all action-specific status icons, the expanded card, and automatic dismissal without spending any model quota.

---

## Privacy & security constraints

1. **Strict redaction**: `gateway/gw/work-island-core.mjs` emits only generic action labels and checklist completion counts — never file paths, command bodies, raw error text, subtask descriptions, or MCP tool names.
2. **Off by default**: `SETTINGS.builtinWorkIsland` defaults to `false`; the app only subscribes to the event bus and pushes frames to `/api/events?notify=1` after you explicitly enable it.
3. **No orphan notifications**: Bound to the lifecycle of `GatewayService` and the local gateway — stopping the service, disconnecting, or turning off the toggle dismisses the notification immediately.
4. **Host authentication**: `Priv.java` enforces `requiresGatewayPeer` verification on `island_set`, `island_preview`, and `island_promo_settings`.
