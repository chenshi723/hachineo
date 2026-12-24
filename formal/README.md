# HachiNeo Formal Verification Suite (`formal/`)

> **English Overview** — Machine-checked formal verification suite for HachiNeo's security boundaries, gateway protocols, Dual-App AI Gateway Bridge (`Peer Bridge`), scheduler arithmetic, and Android native UI/dialog state machines, pinned to **Lean 4.36.0** ([lean-toolchain](./lean-toolchain): `leanprover/lean4:v4.36.0`) using **pure core `Init` only** (zero Mathlib, zero external packages). Across **9 models**, **421 kernel-checked theorems** (**396** public top-level theorems + **25** `private` helper theorems, **0 `sorry`**, **0 custom axioms**) prove positive safety/liveness invariants, construct **91 machine-checked counterexample theorems** (62 against the v0.2.16 baseline + 29 against the new Peer Bridge & Native Dialogs cores), and verify **89 fixed-model theorems**.

**中文定位与基线演进（R-153 + 新核心补齐）**：本目录包含两批 **Lean 4.36.0** 形式化规格模型：
- **早期 7 大封存基线（规格版本 `v0.2.16`，含 `AccessAuth.lean` §4b Peer 入口扩展）**：鉴权防线、文件系统路径隔离、SSE 事件总线与重放背压、任务队列与状态修复、定时调度器、Android 聊天分页滑窗以及权限作用域追踪；
- **新增 2 大核心模型（2026-12 红队体检补齐）**：[PeerBridgeCore.lean](./PeerBridgeCore.lean)（双端 AI 网关直连策略/边界/协议/会话）与 [NativeDialogs.lean](./NativeDialogs.lean)（Android 原生弹窗统一改版布局与生命周期状态机，对应分支 `style/unify-native-dialogs`）。

工具链版本由 [lean-toolchain](./lean-toolchain) 显式锁定为 `leanprover/lean4:v4.36.0`。

### 形式化模型证明 vs 实现回归测试（严禁混称）

| 维度 | 形式化模型证明（本目录 `formal/*.lean`） | 实现回归测试（Node / Java / PBT） |
|---|---|---|
| **验证对象** | 冻结在 **v0.2.16 规格基线**上的数学状态机模型（含历史修复前反例模型，例如 `BusReplay.lean` 中已退役的 pre-v0.2.18 WebUI 消费端 `04-session-flow.js` 投影，以及 `QueueReconcile.lean` 中修复前/后队列决策模型） | 仓库当前正在运行的真实生产 JS/Java 实现（含 v0.2.16 之后的全部演进与重构） |
| **执行入口** | `sh formal/verify.sh`（需本机 Lean 4.36.0） | `node scripts/test.mjs lean4 verify-5track`、`sh scripts/java-tests.sh`、`sh verify/pbt/run.sh --strict` |
| **通过含义** | Lean 4.36.0 内核证明 9 个模型中的 421 条定理逻辑成立、无 `sorryAx`、无自定义公理、无编译警告；**不自动等价于最新生产代码逐行一致** | 真实生产代码在当前提交上通过安全/协议/状态机反例回归与随机属性测试 |
| **演进纪律** | 日常业务改动无需同步重写 1.3 万行 Lean；仅当变更已建模的核心安全/协议不变量时，显式更新对应模型与规格版本标记 | 每次代码合入必须通过 CI 自动化回归门禁，禁止用 `formal/verify.sh` 替代实现测试，也禁止用单测替代形式化模型声明 |

- 相关工程复盘与红队模式总览：[正确性工程、红队复盘与形式化验证闭环](../docs/engineering/correctness-and-redteam.md)
- 项目安全边界与信任假设：[SECURITY.md](../SECURITY.md)
- 原生性能调优与测量体系：[性能工程与 120/144Hz 调优实录](../docs/engineering/performance-engineering.md)

---

## Quickstart / 快速验证

### 1. 运行全量 Lean 4 内核校验（模型证明门禁）

工具链锁定文件：[formal/lean-toolchain](./lean-toolchain)（`leanprover/lean4:v4.36.0`）。

[verify.sh](./verify.sh) 按以下顺序解析 `lean` 可执行文件，并打印实际解析路径与 `--version` 输出：

1. 显式环境变量 `LEAN_BIN`（如指定）；
2. `PATH` 中的 `command -v lean`（设备端 loader 环境典型路径为 `/data/user/0/ha.chi.neo/files/loader-bin/lean`）；
3. 回退路径 `$HOME/.HachiNeo/bin/lean`。

```sh
sh formal/verify.sh
```

[verify.sh](./verify.sh) 会核对实际 `lean --version` 与 [lean-toolchain](./lean-toolchain)（`v4.36.0`）精确匹配，逐一编译检查 `formal/*.lean` 中的全部 9 个模型，输出每条 `#print axioms` 审计结果，并在发现任意版本不匹配、编译错误、警告或 `sorryAx` 时立刻以非零退出码终止。

### 2. 校验单个模型

```sh
lean formal/AccessAuth.lean
lean formal/PathGuard.lean
```

### 3. 运行对应的 Node.js / Java 实现回归测试（与模型证明分列）

```sh
# 后端 Lean 4 & 5-track 专项实现回归套件（须通过 test.mjs 隔离临时目录运行）
node scripts/test.mjs lean4 verify-5track

# Android 纯 JVM + android.jar 实现回归测试（含 PageWindowReducer / PermModeScopeTracker / Verify5TrackFixesTest）
sh scripts/java-tests.sh

# 生产实现属性测试（零模型鸿沟，直连现行 JS/Java 实现）
sh verify/pbt/run.sh --strict
```

---

## Suite Statistics / 套件精确统计

以下统计直接核对自 `formal/*.lean` 源码与 `sh formal/verify.sh` 实测输出：

| 指标 | 实测值 | 说明 |
|---|---:|---|
| 校验工具链 | **Lean 4.36.0** | 由 [lean-toolchain](./lean-toolchain) 锁定为 `leanprover/lean4:v4.36.0`（`aarch64-unknown-linux-gnu` Release 实测全绿） |
| 规格基线版本 | **v0.2.16 + 2026-12 新核心** | 7 套基础模型按 v0.2.16 规格封存（`AccessAuth.lean` 已含 §4b Peer 入口）；2 套新模型对应 `feat/peer-bridge-v2-phase1` 与 `style/unify-native-dialogs` |
| 外部依赖 | **0（纯 `Init`）** | 零 `import`、零 Mathlib、零第三方包，单文件独立编译 |
| 模型文件数 | **9** | 后端网关 6 个 + Android 原生模型 3 个 |
| 总代码行数 | **15,852** | 含 1-to-1 生产代码行号映射、模型定义、证明与公理审计 |
| 定理总数（`theorem`） | **421** | **396** 条公开顶层定理 + **25** 条 `private theorem` 辅助引理（0 条 `lemma`） |
| 反例定理数 | **91** | 62 条 v0.2.16 基线反例 + 14 条 Peer Bridge 反例 + 15 条 Native Dialogs 反例 |
| 修复验证定理数 | **89** | 64 条基线修复证明 + 13 条 Peer Bridge 修复证明 + 12 条 Native Dialogs 修复证明 |
| `#print axioms` 审计条数 | **287** | 仅允许标准内核公理 `propext` / `Classical.choice` / `Quot.sound`（或无公理） |
| `sorry` / `sorryAx` / 自定义 `axiom` | **0** | 强制门禁零容忍 |

---

## 9-Model Index / 9 大形式化模型完整索引表

> 注：表中「定理数」记为 `总计 (公开 + 私有)`；「已落地回归」区分已完成生产修复并入自动化测试的套件，以及作为红队体检修复蓝图的待合入加固模块。

| 模型文件 | 行数 | 定理数 | 对应生产代码模块 | 机器证明核心反例清单（精选） | 修复验证定理（精选） | 对应 Node / Java 回归测试 |
|---|---:|---:|---|---|---|---|
| [AccessAuth.lean](./AccessAuth.lean) | 2,869 | 62 (37+25) | [access.mjs](../gateway/gw/access.mjs)、[server.mjs](../gateway/server.mjs)、[http.mjs](../gateway/gw/http.mjs)、[devside.mjs](../gateway/gw/devside.mjs) | 7 条反例：`counterexample_1_devside_app_get_method_confusion`（`/api/app/*` 允许 GET 触发特权写操作）、`counterexample_2_cookie_post_without_origin_or_fetch_metadata`、`counterexample_3_unauth_non_api_mutates_last_lang`（未鉴权非 API 请求篡改全局 `LAST_LANG`）、`counterexample_4_sigOk_fifo_eviction_enables_replay_universal` 及 `counterexample_4_production_cap_8000_replay`（FIFO 满容驱逐致签名重放）、`counterexample_5_cookie_shadowing_at_9th_match`（第 9 个同名 Cookie 遮蔽）、`counterexample_6_query_token_mints_cookie_in_prefix_mode`（另含 §4b 9 条 Peer 入口隔离定理） | 6 条：`fixed_devside_mutating_ops_require_post`、`fixed_unauth_request_preserves_lastLang`、`fixed_sigOk_unconditional_replay_immunity`、`fixed_cookie_write_requires_origin_and_same_origin_site`、`fixed_prefix_mode_never_sets_query_cookie` | [lean4-p0p1-security-bus.test.mjs](../gateway/tests/lean4-p0p1-security-bus.test.mjs)、[lean4-p2-fixes.test.mjs](../gateway/tests/lean4-p2-fixes.test.mjs) |
| [BusReplay.lean](./BusReplay.lean) | 1,678 | 41 (41+0) | [bus.mjs](../gateway/gw/bus.mjs)、[native.mjs](../gateway/gw/native.mjs)、[queue.mjs](../gateway/gw/queue.mjs) | 11 条反例：`counterexample_resume_perm_mode_time_travel`（`resume=true` 重放旧全局 `perm_mode` 覆写受限轮次）、`counterexample_nonresume_generator_splice_corruption`（重放期间 `splice` 裁剪致丢帧/重复/`data: undefined`）、`counterexample_drain_zeroes_qb_bypass_2x_cap` & `counterexample_direct_write_oversize_bypass`（背压 2× 超限）、`counterexample_cid_base36_collision_829` & `counterexample_cid_collision_orphans_native_ping`（WebView 第 829 号与 Native 第 1 号 base-36 `cid` 冲突）、`counterexample_native_replay_killed_by_live_max`（>8 MiB 重放被 `LIVE_MAX` 误杀）、`counterexample_ping_lies_attached_after_destroy`、`counterexample_reentrant_subscriber_inverts_seq`、`counterexample_stringify_throw_creates_ring_gap` | 7 条：`fixed_resume_perm_mode_no_time_travel`、`fixed_nonresume_shallow_slice_exact`、`fixedConn_preserves_inv`、`fixed_native_replay_survives_within_replay_max`、`fixed_cid_globally_injective`、`fixed_ping_attached_exact`、`fixed_publish_safe_and_ordered` | [lean4-p0p1-security-bus.test.mjs](../gateway/tests/lean4-p0p1-security-bus.test.mjs) |
| [PeerBridgeCore.lean](./PeerBridgeCore.lean) | 1,224 | 44 (44+0) | [peer-bridge-policy.mjs](../gateway/gw/peer-bridge-policy.mjs)、[peer-auth.mjs](../gateway/gw/peer-auth.mjs)、[peer-admin.mjs](../gateway/gw/peer-admin.mjs)、[peer-bridge.mjs](../gateway/gw/peer-bridge.mjs)、[peer-sessions.mjs](../gateway/gw/peer-sessions.mjs)、[leftover.mjs](../gateway/gw/leftover.mjs)、[cc-peer.mjs](../android/assets/bin/cc-peer.mjs) | 14 条反例：`ce_git_grep_glued_O_rce`（粘连 `git grep -Osh` 绕过只读白名单致命令执行）、`ce_rg_bundled_short_flag_L_bypass` & `ce_grep_recursive_deref_R_bypass`（短参数合并/漏禁致软链穿越）、`ce_glued_e_pattern_skips_path_verify`（粘连 `-e<pat>` 致路径提取错位跳过 realpath 校验）、`ce_glued_f_abs_path_bypass`、`ce_review_engine_monitors_allow_ungated_builtins`（Codex/AGY `review` 漏拦内建工具）、`ce_env_scrub_bypasses_inAiTurn`（清环境变量绕过 `cc-peer` 管理边界）、`ce_leftover_warm_daemon_and_unset_rid_evade_rotation`、`ce_peer_admin_two_socket_prompt_leak`（双连接端口抢占窗口）、`ce_parent_abort_starves_remote_slots`、`ce_psig2_cross_peer_identity_confusion` & `ce_presp2_cross_request_response_swap`、`ce_manual_ticket_fifo_evicts_unexpired`、`ce_capacity_evicts_inflight_conversation` | 13 条：`fixed_git_grep_never_allows_short_O`、`fixed_rg_never_allows_symlink_L_or_file_f`、`fixed_grep_never_allows_R_f_or_glued_slash`、`fixed_glued_e_pattern_rejected`、`fixed_unified_monitor_blocks_non_ro_both_engines`、`fixed_ai_lineage_blocks_admin_even_if_env_scrubbed`、`fixed_leftover_detects_any_ticket_holder`、`fixed_peer_admin_single_socket_eliminates_squatter`、`fixed_manual_ticket_never_evicts_unexpired`、`fixed_parent_abort_releases_slot`、`fixed_psig3_uniquely_binds_all_fields`、`fixed_presp3_uniquely_binds_request_and_response`、`fixed_eviction_never_drops_inflight` | [peer-bridge.test.mjs](../gateway/tests/peer-bridge.test.mjs)、[peer-bridge-lean4-fixes.test.mjs](../gateway/tests/peer-bridge-lean4-fixes.test.mjs)（CE-1..CE-14 全量落地回归） |
| [NativeDialogs.lean](./NativeDialogs.lean) | 983 | 39 (39+0) | `ThemeAnchorMenu.java`、`ThemeCompactDialog.java`、`WorkspaceFileMenuPopover.java`、`BrowserWebViewHelper.java`、`WorkspaceFileDialogs.java`、`DrawerDialogs.java`、`TerminalPane.java`、`PdfFileChooser.java`（对应分支 `style/unify-native-dialogs` @ `a6ac8b05`） | 15 条反例：`ce_anchor_splitscreen_dm_width_overflow`（分屏宽度错配溢出）、`ce_anchor_below_clamp_bottom_overflow`、`ce_anchor_above_offscreen_bottom_overflow`（Lean `omega` 内核额外发现 `ThemeAnchorMenu.java:81` 缺 `aboveY + popH <= screenH - margin` 致滚出底边）、`ce_anchor_ime_occlusion`、`ce_anchor_negative_window_x`、`ce_compact_dialog_stale_rotation_clip`、`ce_bounded_card_chrome_overflow_clips_footer`、`ce_drawer_inverted_width_clamp_overflow`、`ce_jsresult_dismissAll_double_settle`（`alert` 二次结算）、`ce_jsresult_dismiss_throw_permanent_deadlock`（WebView JS 永久死锁）、`ce_popover_showAt_false_leaves_zombie_holder`、`ce_compact_cancel_then_confirm_race`、`ce_anchor_null_guard_double_tap`、`ce_uncaught_dismiss_aborts_shell_destroy`、`ce_show_on_finishing_activity_crashes` | 12 条：`fixed_anchor_always_in_safe_rect`（无条件安全区包含）、`fixed_anchor_window_x_nonneg`、`fixed_anchor_rtl_symmetric`（RTL 严格镜像对称）、`fixed_compact_dialog_always_fits_on_resize`、`fixed_drawer_width_always_fits`、`fixed_bounded_card_never_overflows_cap`、`fixed_jsresult_at_most_once_any_trace` & `fixed_jsresult_terminal_exactly_once`（任意轨迹恰结算一次）、`fixed_holder_active_iff_shown`、`fixed_compact_cancel_permanently_blocks_confirm`、`fixed_anchor_always_at_most_once`、`fixed_safe_destroy_and_show_never_crash` | [WorkspaceFileTreeTest.java](../android/tests/ha/chi/neo/ui/files/WorkspaceFileTreeTest.java)（CE-1..CE-14 全量落地回归） |
| [PathGuard.lean](./PathGuard.lean) | 1,891 | 48 (48+0) | [pathguard.mjs](../gateway/gw/pathguard.mjs) | 8 条反例：`counterexample_1a_holdsPrivate_misses_symlinked_workspace_parent`（软链工作区真实物理父目录逃逸保护）、`counterexample_1b_workspaceIds_fails_on_symlinked_private_root_inside_ws`、`counterexample_2_zoneOf_symlink_in_private_to_workspace`、`counterexample_3_zoneOf_dangling_symlink_to_private`、`counterexample_4_isBrainArtifact_accepts_symlink_hardlink_dir_ghost`、`counterexample_5a_isExportArtifact_enoent_fail_open` & `counterexample_5b_isExportArtifact_submount_split_brain`、`counterexample_6_isProtectedRoot_ignores_raw_private_symlink` | 8 条：`fixed_holdsPrivate_protects_real_ancestors`、`fixed_workspaceIds_revoked_when_private_realpath_inside_ws`、`fixed_zoneOf_private_parent_blocks_symlink_to_ws`、`fixed_zoneOf_dangling_symlink_to_private`、`fixed_isBrainArtifact_soundness`、`fixed_isExportArtifact_soundness`、`fixed_isProtectedRoot_protects_private_and_holding`、`fixed_eliminates_all_counterexamples` | [lean4-p0p1-security-bus.test.mjs](../gateway/tests/lean4-p0p1-security-bus.test.mjs) |
| [QueueReconcile.lean](./QueueReconcile.lean) | 2,202 | 57 (57+0) | [queue.mjs](../gateway/gw/queue.mjs)、[reconcile.mjs](../gateway/gw/reconcile.mjs)、[runs.mjs](../gateway/gw/runs.mjs)、[run.mjs](../gateway/gw/run.mjs) | 11 条反例：`ce1_follow_chain_lane_split_dual_runs_and_hold_bypass`（`follow` 链拆车道致同会话双并发 + `holdLane` 漏拦）、`ce2_tryInject_allows_normal_msg_into_sched_run`（普通消息误注入受限 `sched/unattended` 轮次）、`ce3_reconcile_fixRun_coalesces_stale_scan`（修复后合并到修复前脏扫描）、`ce4_trimRunLog_destroys_init_after_phase`（`phase` 阻断 `keepHead` 致裁掉 `init`）、`ce5_clearInterrupted_rollback_desyncs_runMark`、`ce6a_concurrent_reconcileNow_wipes_global_owned`、`ce6b_reconcile_cache_load_accepts_nonarray_samples`、`ce7a_idem_cross_session_swallows_message` & `ce7b_idem_cap_off_by_one`、`ce8_pump_pre_runs_set_rejection_stalls_lane`、`ce9_runFlag_flips_leak_retry_timers` | 17 条：`fixed1_pump_single_session_mutex`、`fixed1_holdLane_holds_all_same_sid`、`fixed1_noteInit_preserves_follow_chain`、`fixed2_tryInject_never_injects_into_restricted`、`fixed3_post_fix_reconcile_observes_post_repair_disk`、`fixed4_trimRunLog_preserves_all_pinned`、`fixed5_clearInterrupted_no_split_brain`、`fixed6a_local_owned_immune_to_interleaving`、`fixed7a_idem_different_session_conflicts`、`fixed8_pre_runs_set_rejection_schedules_pump`、`fixed9_runFlag_preserves_timer_inv` | [lean4-p0p1-queue-reconcile.test.mjs](../gateway/tests/lean4-p0p1-queue-reconcile.test.mjs)、[lean4-p2-fixes.test.mjs](../gateway/tests/lean4-p2-fixes.test.mjs) |
| [Sched.lean](./Sched.lean) | 2,028 | 36 (36+0) | [sched.mjs](../gateway/gw/sched.mjs)（及 Android 闹钟契约） | 11 条反例：`counterexample_endHook_swallows_due_periodic_run`（上一轮收尾吞掉已到点周期任务）、`counterexample_endHook_kills_future_and_rescheduled_once`（手动跑/改期中的 `once` 被旧收尾永久关停）、`counterexample_tick_allows_concurrent_same_task_double_run`（同任务并发叠跑）、`counterexample_pause_skip_binds_stale_nextAt`、`counterexample_cron_null_on_leap_year_dst_fallback` & `counterexample_cron_null_on_leap_day_feb29` & `counterexample_cron_double_fires_on_dst_fallback`（闰年/2月29日/夏令时回拨缺陷）、`counterexample_pushNext_ignores_persisted_retries`（漏报持久化重试致取消系统闹钟）、`counterexample_restoreRetries_32bit_timeout_overflow`（>24.85 天 32-bit `setTimeout` 溢出）、`counterexample_startup_rollback_pulls_nextAt_backward`（NTP 回拨重排拉回今天重跑）、`counterexample_clean_invalid_dates`（接受 `2026-99-99` / `2099-02-31`） | 9 条：`fixed_endHook_preserves_periodic_nextAt`、`fixed_endHook_preserves_future_once`、`fixed_tick_no_concurrent_same_task`、`fixed_pause_skip_binds_exact_nextAt`、`fixed_cron_strictly_gt_from`、`fixed_cron_resolves_dst_and_leap_day`、`fixed_pushNextAt_covers_tasks_and_retries`、`fixed_retry_never_overflows_setTimeout`、`fixed_startup_never_pulls_before_lastFiredAt` | [lean4-p0p1-sched.test.mjs](../gateway/tests/lean4-p0p1-sched.test.mjs)、[lean4-p2-fixes.test.mjs](../gateway/tests/lean4-p2-fixes.test.mjs) |
| [PageWindowReducer.lean](./PageWindowReducer.lean) | 2,081 | 74 (74+0) | [PageWindowReducer.java](../android/java/ha/chi/neo/ui/model/PageWindowReducer.java)、[BlockReducer.java](../android/java/ha/chi/neo/ui/model/BlockReducer.java)、[ChatState.java](../android/java/ha/chi/neo/ui/model/ChatState.java) | 10 条反例：`counterexample_1a_noncontiguous_append_splices_and_clobbers_cursor` & `counterexample_1b_two_step_silent_gap_erasure`（非连续续页强行拼接并抹除缺口信号）、`counterexample_2_compound_cursor_append_mislabels_slice`（复合游标 `4096:120` 续页错标 `4096:0` 致顶裁丢块）、`counterexample_3_refreshTailPage_gap_leaks_live_and_breaks_conservation`（断层路径泄漏 `live:*` 僵尸块破坏计数守恒）、`counterexample_4a_trimPagesFromTop_overdrops_kept_page` & `counterexample_4b_trimBottom_and_resetLive_drift`、`counterexample_5_refreshTailPage_single_page_cursor_mismatch`、`counterexample_6_cursorsContiguous_false_positives`、`counterexample_7_trimPagesFromTop_zero_slice_fabricates_hasMoreOlder`、`counterexample_8_stale_blocksSeq_and_prepend_dup` | 14 条：`fixed_cursorsContiguous_empty_false`、`fixed_cursorsContiguous_sound`、`fixed_appendNewerPage_noncontiguous_noop`、`trimPagesFromTopFixed_conserves_count`、`fixed_appendNewerPage_preserves_invariants`、`fixed_appendNewerPage_compound_cursor_preserved`、`fixed_refreshTailPage_gap_clean`、`fixed_refreshTailPage_conserves_count_all_paths`、`fixed_refreshTailPage_single_page_head_cursor_sync`、`fixed_trimPagesFromTop_zero_drop_preserves_hasMoreOlder` | [NativeBlockCodecTest.java](../android/tests/ha/chi/neo/NativeBlockCodecTest.java)（含 `PageWindow-CE1..CE3` 回归） |
| [PermModeScopeTracker.lean](./PermModeScopeTracker.lean) | 896 | 20 (20+0) | [PermModeScopeTracker.java](../android/java/ha/chi/neo/ui/model/PermModeScopeTracker.java) | 4 条反例：`counterexample_stale_snapshot_corrupts_pending_sync`（本地切全局期间旧 `StateSnapshot` 提前清除同步压制，导致受限 `sched` 轮次被错显为 `bypassPermissions`）、`counterexample_reselect_confirmed_global_leaves_session_override`（重复选择已确认全局模式被跳过导致残留会话覆写）、`counterexample_empty_local_global_wipes_caches`（空白入参误清空作用域缓存）、`counterexample_hello_full_reset_retains_runIdToSid`（`fullReset` 漏清 `runIdToSid` 致已死 run 复活） | 3 条：`fixed_stale_snapshots_are_noop`、`fixed_recovers_after_k_stale_snapshots`、`fixed_empty_local_global_is_noop` | [P2NativeChatAndDrawerTest.java](../android/tests/ha/chi/neo/P2NativeChatAndDrawerTest.java)（含 `PermMode-CX1..CX4` 全量回归） |

---

## Proof Discipline / 形式化证明工程纪律

本套件不是学术玩具，而是面向真实 Android + Node.js 生产代码的工程验证资产，严格遵守以下 5 条铁律：

1. **纯 `Init` 零外部依赖**：全部 9 个文件均不引入 Mathlib 或任何第三方 Lake 依赖，使用 `List Char`、Hinnant 格里高利历双射、参数化 `CryptoOps`、整数安全区几何与可验证有限文件系统表 `TableFS` 构建完全在 Lean 4 内核中规约的模型，确保在移动设备 ARM64 容器内也能直接用单二进制 `lean` 完成全量校验。
2. **零 `sorryAx`、零自定义公理**：每个模型末尾都包含完整的 `#print axioms` 审计段（全套共 287 条）；`verify.sh` 明确拦截任何 `sorryAx`，并确保所有定理仅依赖 Lean 4 内核自带标准公理（`propext`、`Classical.choice`、`Quot.sound`）或不依赖任何公理。
3. **先 1-to-1 忠实建模真实代码，再谈修复**：每个模型的 Section 1/2 严格按生产源码行号 1-to-1 建模当前实现（包括 Java `null` vs `""` 的 `Option String` 区分、Node.js 32-bit `TIMEOUT_MAX = 2^31 - 1` 溢出语义、POSIX `lstat`/`stat`/`realpath`/`(st_dev, st_ino)` 绑定挂载与悬空软链），绝不在建模阶段“悄悄修掉原代码里的坑”。
4. **反例必须双证：内核证明 + 实机/运行时复现**：每条反例定理不仅在 Lean 4 内核中给出机器检查的构造性见证，且在对应的真实 Node.js 网关模块或 Java 17 字节码上独立复现，区分 P0/P1 真实可达缺陷与防御纵深缺口（defensive gap）。
5. **修复必须闭环：通用不变量证明 + 自动化回归**：修复版模型证明的不是“某一个反例不成立”，而是对**任意可达状态、任意合法文件系统、任意时间序列**成立的通用安全/活性不变量（如 `fixed_sigOk_unconditional_replay_immunity`、`fixed_eliminates_all_counterexamples`、`fixed_recovers_after_k_stale_snapshots`），并将对应场景固化进 `gateway/tests/lean4-*.test.mjs` 与 `android/tests/`，确保后续迭代永不回退。

---

## Modeling Boundaries / 建模边界与非目标

为了保持透明，以下边界明确标注在各模型头部注释中，不超出证明所覆盖的范围作过度宣称：

- **密码学原语抽象**：[AccessAuth.lean](./AccessAuth.lean) 将 `sha256` / `hmac` 抽象为满足单射/抗碰撞假设的 `CryptoOps` 参数（通用定理对任意满足该假设的实现成立，未在 Lean 内重新形式化 SHA-256 比特级实现）。
- **有界缓存抽象**：[PermModeScopeTracker.lean](./PermModeScopeTracker.lean) 将 128 项 LRU `BoundedScopeMap` 抽象为无界偏函数 `SMap`（LRU 淘汰行为由 Java 单测覆盖）。
- **并发与底层 I/O**：模型覆盖单线程事件循环交错（Node.js 异步 `await` 切点、重入回调、Android 主线程/后台快照交错）与 POSIX 文件系统元语义，不替代 OS 内核、JVM 垃圾回收或磁盘掉电原子性的硬件级验证。
- **未合入加固项透明区分**：针对 [AccessAuth.lean](./AccessAuth.lean) / [PathGuard.lean](./PathGuard.lean) 中的部分纵深加固项，修复模型与通用证明已完整就绪，作为后续安全演进的机器校验基线。
