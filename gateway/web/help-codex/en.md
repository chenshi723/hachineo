# Codnexture Help

Codnexture runs the native **OpenAI Codex CLI** (`codex app-server`) directly on Android phones and tablets, pairing a pure-native UI with a full local Linux development toolchain so Codex can read/edit workspace files, run commands, inspect diffs, and preview local servers.

## Quick Start

1. **Install the Devkit & 16KB-Aligned Binary**: On first launch, pick the modules you want (resumable download). Codnexture automatically installs the arm64 16KB-page-aligned Codex CLI binary and matching toolchain.
2. **Sign In with ChatGPT or Add an API Key**: Open **Settings → Provider & Model** to sign in with your ChatGPT account (browser OAuth or device code), or configure an OpenAI API Key / custom API endpoint.
3. **Start a Conversation**: Tap ＋ on the top bar or **New Chat** in the drawer, optionally picking a workspace project.
4. **Pick Reasoning Effort & Approval Mode**: Switch model, **Reasoning Effort**, and approval/sandbox policy right below the composer. Edits and shell commands ask for approval before running unless relaxed.

## Interface Overview

The top bar keeps workspace shortcuts tucked under ⋯ by default. Tap ⋯ to expand them and tap again to collapse; your layout preference is remembered across launches.

| Button | Action |
|---|---|
| 📁 | File Browser: inspect, edit, and preview workspace files & Git diffs |
| >_ | Terminal: shares the exact same local toolchain as Codex |
| 🌐 | Browser: preview local dev servers and web links (docked right on tablets) |
| ‹› | Command Palette: quick access to slash commands, skills, and actions |
| ＋ | New Conversation |
| ⋯ | Expand / collapse the top-bar shortcuts above |

Tap the top-left menu button to open the drawer: switch between Conversations, Projects, Scheduled Tasks, and **More** (Extensions, Capabilities, Usage, Help, Changelog), browse recent chats in the middle, or open Settings from the account footer.

The hairline bar along the bottom of the top bar tracks **context usage**, while the subtitle summarizes context and active quota (5-hour / 7-day rate windows for ChatGPT sign-in, or daily token spend for API Key providers). Tap the summary to view details. Below the input box, tap to change model, **Reasoning Effort**, or approval mode.

## Sign-In & Providers

- **ChatGPT Account (Browser OAuth / Device Code)**: Authorize cleanly in the system browser via OAuth callback or one-time device code—Codnexture never handles your password. Once signed in, Settings and the quota sheet display your 5-hour primary and 7-day secondary rate-limit windows.
- **OpenAI API Key**: Connect directly with an official OpenAI API Key over the Responses API, with a one-tap **Clear Key** action whenever you want to remove credentials.
- **Custom API Endpoint**: Configure an OpenAI-compatible Endpoint URL, API Key, wire API (`responses` or `chat_completions`), and extra models in **Settings → Provider & Model**. Saving an empty Endpoint URL cleanly restores the default official address. Fetch upstream model catalogs in one tap, or enter model IDs manually when a provider hides `/v1/models`.
- **Per-Model Reasoning Effort**: Each model declares which reasoning effort tiers (`low`, `medium`, `high`, `xhigh`) it supports. Switching models automatically filters the selector and safely downgrades unsupported effort tiers with a clear notice.

## Chat & Slash Commands

- **Sending & Queueing**: Press Enter to send; follow-up messages sent while a turn is running queue cleanly, or tap ⚡ to steer the active turn.
- **Built-In Codex Slash Commands**: Open ＋ beside the composer or type `/` to invoke:
  - `/plan`: enter read-only planning mode before applying edits
  - `/compact`: summarize and compact the conversation context
  - `/diff`: inspect current workspace changes
  - `/review`: run a structured code review on current changes
  - `/undo`: revert recent workspace edits
  - `/status`: display active session, model, approval policy, and quota status
- **Attachments & Mentions**: Use ＋ to attach files, capture photos (scaled to 2048px max edge), take screenshots (long-press for a 5-second delay to switch apps), or browse workspace files; type `@` to reference files inline.
- **Tool Timeline & Interactive Prompts**: Command runs, patches, and user-input requests appear as structured collapsible cards; approval and question cards auto-expand and trigger background notifications.

## Approvals & Sandbox Model

Codnexture combines Codex CLI **approval policies** with **sandbox boundaries** to keep your workspace safe:

| Mode | Behavior |
|---|---|
| Ask Me (Default) | Reads run silently; file edits, shell commands, and network actions ask first |
| Accept Edits | Workspace edits run automatically; shell commands still ask first |
| Plan | Read-only analysis and planning; executes only after you approve the plan |
| Deny Unasked | Automatically declines approval prompts—ideal for unattended scheduled runs |
| Allow All | Skips routine confirmations; use only for tasks and repos you fully trust |

- **Sandbox Boundaries**: Standard runs confine writes to the active workspace; read-only modes block disk writes altogether.
- **Sensitive Action Guard (Always On)**: Reading secrets/credentials (`.env`, SSH keys, API keys), screen/accessibility automation, clipboard reads, or external file sharing always trigger a red-bordered confirmation card—even under Allow All.
- **Credential & Storage Isolation**: Codex configuration, sign-in tokens, and API keys stay inside private app storage (`~/.codex`). Shared external workspace files live under `/sdcard/codnexture`.

## Projects (AGENTS.md) & Scheduled Tasks

- **Project Instructions & Config**: Each project maps to a workspace directory. Codex automatically loads `AGENTS.md` (and `AGENTS.override.md`) for project instructions and `.codex/config.toml` for project-scoped MCP and runtime settings. Edit `AGENTS.md` and set per-project default model, reasoning effort, and permissions from the **Projects** page.
- **Scheduled Tasks**: Run local tasks on daily, weekly, monthly, interval, or cron schedules. Unattended runs deny unapproved escalations automatically and support Wi-Fi / charging constraints plus per-run and daily limits.

## Skills, Commands & Extensions

- **Skill Directories**:
  - `~/.codex/skills`: managed and imported skills—create, edit, and import directly in-app.
  - `~/.agents/skills`: shared skills—toggle cleanly between **On** and **Off** in **Extensions → Skills** (takes effect on the next turn).
- **Custom Slash Commands**: Save reusable prompts globally (`~/.codex/commands`) or per project (`.codex/commands`); `$ARGUMENTS` expands with whatever you type after the command name.
- **MCP Servers**: Add, edit, and remove MCP servers from **Extensions → MCP** or `.codex/config.toml` (secret tokens display by name only).
- **Devkit Modules & pkg**: Install optional Python, Rust, Go, Node, Chromium, and build modules on demand, or manage Termux-compatible packages via `pkg` in the terminal.

## Files, Terminal, Browser & Shizuku

- **Files & Native Editor**: Syntax highlighting, line numbers, Git diff gutters, conflict detection, and inline Markdown / image / PDF / HTML / Office previews.
- **Multi-Tab Terminal & Built-In Browser**: Terminal includes an Esc / Tab / Ctrl / arrow key accessory bar; the built-in browser previews `127.0.0.1` dev servers while OAuth sign-in always opens in the system browser.
- **Shizuku & Device Tools**: Split-screen wireless debugging pairing and optional keepalive unlock audited `priv 'command'` execution with per-command confirmation. Device Tools and Memory Guard stay off by default until enabled in **Settings → Device & Permissions**.

## Updates, 16KB Compatibility & Troubleshooting

- **16KB Page-Size Support**: Codnexture ships and verifies arm64 binaries aligned for Android 15+ 16KB memory pages, checking release manifests and signatures before every install or upgrade with rollback safety.
- **Dual APK Targets**: Standard builds maximize compatibility, while `targetSdk 36` builds support newer devices that restrict lower targetSdk installs; both share identical features and data.
- **Diagnostics & Encrypted Backup**: Open **Settings → Troubleshooting** for verification logs, repair ledger, and redacted diagnostic bundles (never includes keys or chat contents), or use end-to-end encrypted private backups under **Settings**.

## Known Issues & Workarounds

- Workaround · Xiaomi / OPPO / vivo / Huawei · **Background tasks killed aggressively**: Set Codnexture battery policy to Unrestricted, enable auto-start, and lock the card in Recents.
- Workaround · RedMagic / Nubia · **Background network frozen after ~90s**: Allow background running and unrestricted battery usage in Android App Info.
- Workaround · All · **Custom API endpoint returns an empty model catalog**: Some providers disable `/v1/models`; enter your default model ID directly in Provider Settings and save.
- Workaround · All · **ChatGPT OAuth does not return automatically to the app**: Switch to **Device Code** sign-in on the login card and enter the one-time code in your browser.
