<!-- AUTO-GENERATED READ-ONLY REFERENCE FROM tests/contracts/protocol-v3.json -->
<!-- Do not edit manually. Regenerate via: python3 -B toolchain/protocol_v3_sync.py --render-doc -->

# DroidHand Protocol v3 Reference (Read-Only)

单一协议来源：[`tests/contracts/protocol-v3.json`](tests/contracts/protocol-v3.json)。
Android/DroidHand 运行时**不加载**第二套 JSON 路由总表；本文件仅作为只读说明并由 `toolchain/protocol_v3_sync.py` 双向核验。

## 版本矩阵（显式区分包版本、服务版本与协议版本）

| 维度 | 当前值 | 声明位置 | 说明 |
| --- | --- | --- | --- |
| APK 默认包版本 | `1.3.3` (`versionCode 11`) | `app/build.gradle`, `build-apk.sh` | 独立辅助 APK 构建默认值，不等同于已装设备版本 |
| 本地 HTTP 桥服务 | `1.3.3` | `app/src/main/java/com/local/droidhand/HttpServer.java` | `/health` 返回的桥服务版本号 |
| MCP 服务 | `1.3.3` (MCP `2024-11-05`) | `droidhand-mcp.mjs` | `initialize` 返回的 `serverInfo.version` 与 `protocolVersion` |
| 通信协议 | `v3` (`protocol: 3`) | `tests/contracts/protocol-v3.json` | 桥接、CLI、MCP 三端共享协议代际 |

## 仓外技能交接说明

- 本仓库工具链（`protocol_v3_sync.py`、`droidhand-lint.py`、测试套件）**严禁读写仓外文件**（包括用户目录或插件目录下的外部 `SKILL.md`）。
- 若调整了 `tests/contracts/protocol-v3.json` 中的路由、动作、别名、状态码或版本矩阵：先在本仓完成三端代码修改、重生成本文件并通过 `protocol_v3_sync.py --check`，再按版本变更说明向仓外技能包另行交接更新。

## 桥接服务路由（38 路 / 40 方法路径对）

- 传输：`http://127.0.0.1:18765-18774` · 鉴权头：`X-DroidHand-Token` · 公开例外：`GET /health`

| 路径 | 方法 | 公开 | 响应类型 | 重试性 | 客户端 |
| --- | --- | --- | --- | --- | --- |
| `/health` | `GET` | yes | `json` | `read_only` | cli, mcp |
| `/handshake` | `POST` | no | `json` | `idempotent` | mcp |
| `/apps` | `GET` | no | `json` | `read_only` | cli, mcp |
| `/app/launch` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/app/shortcuts` | `GET` | no | `json` | `read_only` | cli |
| `/app/shortcut` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/intent/start` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/intent/share` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/screen/tree` | `GET` | no | `json` | `read_only` | cli, mcp |
| `/screen/current` | `GET` | no | `json` | `read_only` | cli |
| `/screen/find` | `GET` | no | `json` | `read_only` | cli |
| `/screen/wait` | `GET / POST` | no | `json` | `read_only` | cli, mcp |
| `/screen/shot` | `GET` | no | `image_or_json` | `read_only` | cli, mcp |
| `/screen/tap` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/screen/longpress` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/screen/input` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/screen/blind_input` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/screen/swipe` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/screen/pinch` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/screen/drag` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/screen/key` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/screen/batch` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/clipboard` | `POST` | no | `json` | `idempotent` | cli |
| `/kill_switch` | `GET / POST` | no | `json` | `idempotent` | cli, mcp |
| `/notifications` | `GET` | no | `json` | `read_only` | cli, mcp |
| `/notifications/wait` | `GET` | no | `json` | `read_only` | cli, mcp |
| `/notifications/reply` | `POST` | no | `json` | `non_idempotent` | cli, mcp |
| `/vscreen/create` | `POST` | no | `json` | `idempotent` | mcp |
| `/vscreen/status` | `GET` | no | `json` | `read_only` | cli, mcp |
| `/vscreen/register` | `POST` | no | `json` | `idempotent` | cli |
| `/vscreen/destroy` | `POST` | no | `json` | `idempotent` | cli, mcp |
| `/vscreen/clear` | `POST` | no | `json` | `idempotent` | cli, mcp |
| `/vscreen/slots` | `GET` | no | `json` | `read_only` | cli, mcp |
| `/vscreen/slot/create` | `POST` | no | `json` | `non_idempotent` | cli |
| `/vscreen/slot/destroy` | `POST` | no | `json` | `idempotent` | cli, mcp |
| `/vscreen/slot/idle` | `POST` | no | `json` | `idempotent` | cli |
| `/ime/status` | `GET` | no | `json` | `read_only` | *(loopback/test only)* |
| `/ime/restore` | `POST` | no | `json` | `idempotent` | *(loopback/test only)* |

## 虚拟屏核心路由（18 路 / 19 方法路径对）

- 传输：`http://127.0.0.1:<ephemeral>` · 鉴权头：`X-DroidHand-Vscreen` · 公开例外：`GET /ping`

| 路径 | 方法 | 公开 | 响应类型 | 重试性 | 调用方 |
| --- | --- | --- | --- | --- | --- |
| `/ping` | `GET` | yes | `json` | `read_only` | vscreen_manager, cli |
| `/status` | `GET` | no | `json` | `read_only` | vscreen_manager |
| `/touch` | `POST` | no | `json` | `idempotent` | vscreen_manager |
| `/snapshot` | `GET` | no | `image_or_json` | `read_only` | http_server |
| `/wait_settle` | `GET` | no | `json` | `read_only` | vscreen_manager |
| `/launch` | `POST` | no | `json` | `non_idempotent` | vscreen_manager |
| `/start_activity` | `POST` | no | `json` | `non_idempotent` | vscreen_manager |
| `/input` | `POST` | no | `json` | `non_idempotent` | vscreen_manager |
| `/clipboard` | `GET / POST` | no | `json` | `idempotent` | vscreen_manager |
| `/shortcuts` | `GET` | no | `json` | `read_only` | vscreen_manager |
| `/ime/switch` | `POST` | no | `json` | `idempotent` | vscreen_manager |
| `/ime/restore` | `POST` | no | `json` | `idempotent` | vscreen_manager |
| `/ime/status` | `GET` | no | `json` | `read_only` | vscreen_manager |
| `/slots` | `GET` | no | `json` | `read_only` | vscreen_manager |
| `/slot/create` | `POST` | no | `json` | `non_idempotent` | vscreen_manager |
| `/slot/destroy` | `POST` | no | `json` | `idempotent` | vscreen_manager |
| `/slot/idle` | `POST` | no | `json` | `idempotent` | vscreen_manager |
| `/destroy` | `POST` | no | `json` | `idempotent` | vscreen_manager, cli |

## 动作、批处理上限与参数别名

- 单步动作（13 项）：`tap`, `longpress`, `input`, `blind_input`, `swipe`, `pinch`, `drag`, `key`, `open`, `launch`, `shortcut`, `share`, `wait`
- 单步锚点：`center`, `left`, `right`, `top`, `bottom`, `a11y` · 动作后观察：`auto`, `diff`, `full`, `visual`, `none`
- 批处理动作（13 项，上限 `1..50` 步，推荐 `2-8` 步）：`tap`, `longpress`, `input`, `blind_input`, `swipe`, `pinch`, `drag`, `key`, `wait_for`, `wait_gone`, `scroll_to`, `dismiss_if`, `assert`
- 参数别名：批处理步骤 `action` → `op`；MCP `dh_act(action="launch")` 与 CLI `launch` 将 `query` → `name`；MCP `dh_act(action="input", blind=true)` 路由至 `/screen/blind_input`
- MCP 工具（4 项）：`dh_observe`, `dh_act`, `dh_batch`, `dh_manage` · `dh_observe` 模式：`tree`, `visual`, `both`, `crop`
- `dh_manage` 操作（13 项）：`health`, `apps`, `vscreen_create`, `vscreen_status`, `vscreen_clear`, `vscreen_destroy`, `vscreen_slots`, `notifications`, `notifications_wait`, `notifications_reply`, `kill_switch`, `memory_get`, `memory_record`

## 错误状态码与安全护栏

- L2 确认：`confirmation_required` (HTTP `428`, TTL `30000 ms`)
- 只读预览：`dry_run_preview`（`dry_run_preview_only=true`, `dry_run_issues_confirm_token=false`）
- 急停熔断：`kill_switch_active` (HTTP `423`)

| 服务 | 错误码 → HTTP 状态码 |
| --- | --- |
| Bridge | `bad_request`=400, `invalid_json`=400, `invalid_parameter`=400, `missing_steps`=400, `too_many_steps`=400, `unsupported_protocol`=400, `missing_build_id`=400, `invalid_features`=400, `unsupported_scope`=400, `unauthorized`=401, `session_revoked`=401, `protected_package_blocked`=403, `origin_forbidden`=403, `capability_disabled`=403, `not_found`=404, `method_not_allowed`=405, `request_timeout`=408, `a11y_timeout`=408, `stale_element_ref`=409, `slot_limit_reached`=409, `duplicate_request_id`=409, `revoked_or_mismatched_epoch`=409, `notification_expired`=410, `body_too_large`=413, `clipboard_too_large`=413, `kill_switch_active`=423, `confirmation_required`=428, `headers_too_large`=431, `internal_error`=500, `transfer_encoding_unsupported`=501, `a11y_busy`=503, `safety_check_failed`=503 |
| Core | `bad_request`=400, `invalid_json`=400, `invalid_parameter`=400, `unauthorized`=401, `protected_package_blocked`=403, `not_found`=404, `method_not_allowed`=405, `request_timeout`=408, `slot_limit_reached`=409, `body_too_large`=413, `clipboard_too_large`=413, `headers_too_large`=431, `internal_error`=500, `transfer_encoding_unsupported`=501, `server_busy`=503 |

## 握手、能力协商与即时撤销策略

- 握手字段：`protocolVersion`, `buildId`, `features`（兼容旧客户端字段：`protocol`, `version`, `service`）
- 无归属能力默认状态：`disabled`（仅开启双方已证明且有明确归属的能力）
- 确认语义：逐范围单次确认（`single_consent_extends_session=false`），重连不恢复旧许可（`restore_on_reconnect=false`）
- 即时撤销触发事件：`background`, `downgrade`, `exit`, `service_disconnect`, `user_disable`, `kill_switch`
- 显式执行结果状态：`submitted`, `prefilled`, `waiting_user`, `succeeded`, `cancelled`, `timed_out`, `unsupported`（打开预填/通知永不记为 `succeeded`）

| 能力名 | 归属模块 | 授权范围 |
| --- | --- | --- |
| `clipboard` | `bridge.clipboard` | `clipboard` |
| `ime` | `bridge.ime` | `screen_input` |
| `intent_open` | `bridge.intent` | `intent_open` |
| `intent_share` | `bridge.intent` | `intent_share` |
| `joint_action` | `bridge.batch` | `joint_action` |
| `notifications` | `bridge.notifications` | `notifications` |
| `screen_input` | `bridge.a11y` | `screen_input` |
| `screen_read` | `bridge.a11y` | `screen_read` |
| `screen_swipe` | `bridge.a11y` | `screen_swipe` |
| `screen_tap` | `bridge.a11y` | `screen_tap` |
| `screenshot` | `bridge.a11y` | `screenshot` |
| `vscreen` | `core.vscreen` | `vscreen` |

## 三端受保护包与宿主包单一真源

- 宿主包（5 项）：`cc.codroid`, `cc.fork.v4`, `ha.chi.codnexture`, `ha.chi.mia`, `ha.chi.neo`
- 伴生宿主包（2 项）：`ha.chi.codnexture`, `ha.chi.neo`
- 系统屏蔽包（2 项）：`com.android.systemui`, `com.local.droidhand`
- 受保护包（55 项）+ 前缀 `keepass2android.*` + 当前调用方自身包名默认受保护。
