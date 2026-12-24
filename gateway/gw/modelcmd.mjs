import { LAST_LANG, log, tr, tz } from "./config.mjs";
import { SETTINGS, saveSettings } from "./settings-store.mjs";
import { PROVIDER, providerById, usesAcp } from "./providers.mjs";
import { clampAutoCompact, defaultCompactLine, defaultAcpCompactLine, effectiveAutoCompact, effortLevelsOf, fetchModels, normEffort } from "./models.mjs";
import { effectiveModel, setSessModel } from "./sessmodel.mjs";
import { getEngineName } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { evictCodexShardsForConfigChange } from "./providers-sync.mjs";

// 本地命令不经过 sendJson：在 reply 前按最近一次请求的界面语言即时翻译（#280）。
const L = (k, v) => tr(LAST_LANG, tz(k, v));

// ── /model 与 /effort：由网关本地处理 ─────────────────────────────────
// 为什么不让 CLI 自己处理：内置 /model 只改「当前会话」，
// 而每次调用可能是新进程 —— 下一条消息就忘了。所以由网关记：
// 在会话里打 → 只改这个会话（sid）；新会话里打（还没会话号）→ 改全局默认。
/** 根据当前模型真实支持的思考档位动态解析别名（highest/lowest/normal/medium/xhigh） */
export function resolveEffortAlias(arg, levels, isCodex = false) {
  if (!Array.isArray(levels) || !levels.length) return "";
  const t = String(arg || "").toLowerCase().trim();
  const topLevel = levels[levels.length - 1];
  const bottomLevel = levels[0];
  const midLevel = levels.includes("medium") ? "medium" : (levels.includes("high") ? "high" : bottomLevel);
  const aliasMap = isCodex
    ? { highest: topLevel, lowest: bottomLevel, normal: midLevel }
    : {
        medium: levels.includes("medium") ? "medium" : (levels.includes("high") ? "high" : topLevel),
        xhigh: levels.includes("xhigh") ? "xhigh" : (levels.includes("max") ? "max" : topLevel),
        highest: topLevel,
        lowest: bottomLevel,
        normal: midLevel,
      };
  const alias = aliasMap[t];
  return alias && levels.includes(alias) ? alias : "";
}

/** 网关自己处理的命令：不交给引擎，也就不能插进正在跑的进程（queue.mjs 的 tryInject） */
export const LOCAL_CMD_RE = /^\/(model|models|effort|autocompact)(?:\s+([\s\S]*))?$/i;
export async function handleLocalCommand(name, arg, reply, sid, stopped = () => false) {
  // 清单、档位、校验都按这个会话真跑的那家：钉的 → 项目默认 → 全局（和 run.mjs、/api/models 同一套，#78）
  const now = effectiveModel(sid);
  const P = providerById(now.provider) || PROVIDER;
  const models = await fetchModels(false, P, { guess: true });   // 只是读清单：走 10 分钟缓存，项目那家清单地址慢时别每次干等
  // 等清单期间用户点了停止：这条命令就算撤回了，迟到的清单不能再改型号、强度或压缩线（#142-1）
  if (stopped()) return reply(L("已停止，没有改动。"), name === "models" ? "model" : name);
  const curId = now.model, curEff = now.effort;
  // 只认同名的：指定的型号不在清单里就当不知道窗口，别借默认或第一项的（#82）；没指定才按那家默认 / 第一项
  const want = curId || P.defaultModel;
  const cur = want ? models.find((m) => m.id === want) : models[0];
  const commit = (patch) => {
    // 等清单期间这个会话真跑的那家可能被改了（比如项目默认接口 A→B，审查 #122-2）：这里选中的型号是按旧那家的
    // 清单校验的，不能再写到新那家名下。同一家里型号、思考强度被别处（会话面板、设置页）改了也一样：
    // 那是更晚的选择，旧命令不能盖掉它。三样有一样变了就作废这次命令，让用户按现在的设置重来。
    const n = effectiveModel(sid), nowP = providerById(n.provider) || PROVIDER;
    if (nowP.id !== P.id || n.model !== now.model || n.effort !== now.effort) return false;
    if (sid) { setSessModel(sid, patch); return true; }
    const prevModel = SETTINGS.model, prevEffort = SETTINGS.effort;
    if (patch.model !== undefined) SETTINGS.model = patch.model || null;
    if (patch.effort !== undefined) SETTINGS.effort = patch.effort || null;
    if (!saveSettings()) {
      SETTINGS.model = prevModel;
      SETTINGS.effort = prevEffort;
      return "write_failed";
    }
    return true;
  };
  const staleReply = (tag, res) => reply(
    res === "write_failed"
      ? L("没改成：设置没能写入磁盘（存储可能满了或没有权限）。")
      : L("没改成：等型号清单的时候，这个会话的接口、型号或思考强度在别处被改过了。请按现在的设置重新执行一遍。"),
    tag
  );
  const scope = sid ? L("（只改这个会话）") : L("（改的是全局默认）");
  const join = (items) => items.join(L("、"));
  const providerName = (LAST_LANG && !LAST_LANG.startsWith("zh") && P.labelEn) ? P.labelEn : (P.label || P.id);

  // ── /autocompact ──
  // 存进设置（和设置页那一栏是同一个值），下一轮起生效，前端收到 run_end 就刷新刻度。
  if (name === "autocompact") {
    const win = Number(cur && cur.context_window) || 0;
    const fmt = (n) => (n >= 1e6 ? +(n / 1e6).toFixed(2) + "M" : Math.round(n / 1000) + "k");
    if (!arg) {
      const v = effectiveAutoCompact();
      // MIG-3：显示侧与触发侧一致——ACP 模式下默认线走 defaultAcpCompactLine；Codex 未设时交由引擎按模型窗口决定。
      const isCodexProv = Boolean(P && (P.group === "codex" || P.protocol === "codex-relay"));
      const acp = usesAcp(P);
      const d = (v || isCodexProv) ? null : (acp ? defaultAcpCompactLine(win, P) : defaultCompactLine(win, P));
      const codex = engineProfile(getEngineName()).isCodex;
      const line = v
        ? fmt(v) + " tokens"
        : d
          ? (acp ? L("默认 {n} tokens（按窗口的八成）", { n: fmt(d) }) : L("默认 {n} tokens（第三方型号按窗口的八成）", { n: fmt(d) }))
          : (codex ? L("默认（由 Codex 按模型窗口决定）") : L("默认（由 Antigravity 按模型窗口决定）"));
      const window = win ? L("　（当前模型窗口 {n}）", { n: fmt(win) }) : "";
      return reply(
        L("自动压缩线：**{line}**{window}\n\n用法：`/autocompact 400k`、`/autocompact 1m`；恢复默认：`/autocompact off`。设置页「自动压缩」一栏是同一个值。", { line, window }),
        "autocompact"
      );
    }
    const a = arg.trim().toLowerCase();
    let n = null, rawN = null;
    if (!/^(off|default|reset|auto|0)$/.test(a)) {
      const m = a.match(/^(\d+(?:\.\d+)?)\s*([km]?)$/);
      if (!m) return reply(L("看不懂 `{arg}`。写成 `400k`、`1m` 或纯数字；恢复默认用 `off`。", { arg: arg.trim() }), "autocompact");
      n = Math.round(Number(m[1]) * (m[2] === "m" ? 1e6 : m[2] === "k" ? 1e3 : 1));
      if (n < 10000) return reply(L("{n} 太小了，压缩线至少 10k。", { n: fmt(n) }), "autocompact");
      // 与 effectiveAutoCompact()、设置页同一口径：仅认 100k–1M，存钳制后的值，回复也写钳制后的值（C10）。
      rawN = n;
      n = clampAutoCompact(n);
    }
    const prevAc = SETTINGS.autoCompactWindow;
    SETTINGS.autoCompactWindow = n;
    const persisted = saveSettings();
    if (SETTINGS.autoCompactWindow !== prevAc) evictCodexShardsForConfigChange("", "auto_compact_changed");
    log(`⌘ /autocompact → ${n || "(默认)"}`);
    const codex = engineProfile(getEngineName()).isCodex;
    return reply(
      (n ? L("自动压缩线已设为 **{n} tokens**。上下文达到该阈值时将自动执行 `/compact`（若当前已超过会立即触发）。", { n: fmt(n) })
        : (codex ? L("自动压缩线已恢复默认（由 Codex 按模型窗口决定）。") : L("自动压缩线已恢复默认（由 Antigravity 按模型窗口决定）。"))) +
      (n && n !== rawN ? L("\n\n> **注意**：你填的 {raw} 超出可用范围 100k–1M，已按 {n} 生效。", { raw: fmt(rawN), n: fmt(n) }) : "") +
      (n && win && n > win ? L("\n\n> **注意**：比当前模型的窗口（{n}）还大，实际会先撞上窗口上限。", { n: fmt(win) }) : "") +
      (persisted ? "" : L("\n\n> **注意**：设置没能写入磁盘，只在本次运行内生效；重启后会恢复。")),
      "autocompact",
      { autoCompactSet: !!(n && n > 0), autoCompactWindow: n }
    );
  }

  // ── /model ──
  if (name === "model" || name === "models") {
    const codex = engineProfile(getEngineName()).isCodex;
    if (!arg) {
      // 原生厂商：不列清单，也不劝你手选
      if (!models.length) {
        return reply(
          codex
            ? L("当前厂商：**{provider}**（原生）\n\n> 该厂商由 Codex 自己决定模型，未提供可切换的模型清单 —— `/model` 在此不适用。\n> 若要指定，可直接写进 `ccapp-providers.json` 的 `defaultModel`。", { provider: providerName })
            : L("当前厂商：**{provider}**（原生）\n\n> 该厂商由 Antigravity 自己决定模型，未提供可切换的模型清单 —— `/model` 在此不适用。\n> 若要指定，可直接写进 `ccapp-providers.json` 的 `defaultModel`。", { provider: providerName }),
          "model"
        );
      }
      const lines = models.map((m) => {
        const on = m.id === curId ? "**▸** " : "　　";
        const img = (m.input_modalities || []).includes("image") ? L(" · 支持图片") : "";
        const eff = (Array.isArray(m.effort?.supported_levels) ? m.effort.supported_levels : []).join(" / ");
        // MIG-4：未知窗口写“未知”而非 0k
        const ctx = m.context_window ? Math.round(m.context_window / 1024) + "k" : L("未知");
        return L("{on}`{id}` — {name}\n　　上下文 {ctx}{img} · effort {eff}", { on, id: m.id, name: m.name || "", ctx, img, eff });
      }).join("\n\n");
      const note = P.nativeModels
        ? (codex ? L("> 模型名由 Codex 直接解析，写错会直接报错。") : L("> 模型名由 Antigravity 直接解析，写错会直接报错。"))
        : L("> 第三方厂商对不认识的名字**可能静默回落**，所以这里挡一道，免得你以为切成功了。");
      return reply(
        L("当前厂商：**{provider}**\n当前模型：**{model}**　（effort **{effort}**）\n\n可用模型：\n\n{lines}\n\n用法：`/model <id>`　切换思考强度：`/effort`\n\n{note}", {
          provider: providerName, model: curId || (codex ? L("(由 Codex 决定)") : L("(由 Antigravity 决定)")), effort: curEff || L("默认"), lines, note,
        }),
        "model"
      );
    }
    const t = arg.toLowerCase().trim();
    let target = models.find((m) => m.id.toLowerCase() === t)
      || models.find((m) => (m.name || "").toLowerCase() === t);
    if (!target) {
      // MIG-5：子串命中多个时不直接取第一个，回复候选清单让用户用完整 id 再选；只命中一个时照常切。
      const subs = models.filter((m) => m.id.toLowerCase().includes(t));
      if (subs.length > 1) {
        const shown = subs.slice(0, 20);
        const more = subs.length > shown.length ? L("\n\n（还有 {n} 个匹配，未列出）", { n: subs.length - shown.length }) : "";
        const lines = shown.map((m) => L("- `{id}`{name}　上下文 {ctx}", {
          id: m.id,
          name: m.name ? L("（{name}）", { name: m.name }) : "",
          ctx: m.context_window ? Math.round(m.context_window / 1024) + "k" : L("未知"),
        })).join("\n");
        return reply(L("有多个模型匹配 `{arg}`，请用完整 id 再选一次：\n\n{lines}{more}", { arg, lines, more }), "model");
      }
      if (subs.length === 1) target = subs[0];
    }
    if (!target) {
      if (!models.length) {
        return reply(
          codex
            ? L("当前厂商（**{provider}**）未提供模型清单，`/model` 不适用。\n> 原生厂商由 Codex 自己决定模型；要指定就改 `ccapp-providers.json` 的 `defaultModel`。", { provider: providerName })
            : L("当前厂商（**{provider}**）未提供模型清单，`/model` 不适用。\n> 原生厂商由 Antigravity 自己决定模型；要指定就改 `ccapp-providers.json` 的 `defaultModel`。", { provider: providerName }),
          "model"
        );
      }
      return reply(
        L("没有模型 `{arg}`。\n\n可用：{models}\n\n（{provider} 收到不认识的名字可能静默回落，所以这里挡住，免得你以为切成功了）", {
          arg, models: join(models.map((m) => "`" + m.id + "`")), provider: providerName,
        }),
        "model"
      );
    }
    const eff = normEffort(target, curEff, P);
    const effChanged = eff !== curEff;
    const cr = commit({ model: target.id, effort: eff || "" });
    if (cr !== true) return staleReply("model", cr);
    const ctx = target.context_window ? Math.round(target.context_window / 1024) + "k" : L("未知");
    const effortChange = effChanged
      ? (eff ? L("- **注意**：原 effort 该模型不支持，已调为 `{eff}`\n", { eff }) : L("- **注意**：原 effort 该模型不支持，已调为默认（未设置）\n"))
      : "";
    return reply(
      L("已切换到 **{model}**{name}\n\n- 上下文窗口：{ctx}\n- 输入模态：{modalities}\n- effort 档位：{levels}\n{effortChange}\n下一条消息生效{scope}。", {
        model: target.id, name: target.name ? L("（{name}）", { name: target.name }) : "", ctx,
        modalities: (target.input_modalities || []).join(" / "), levels: (target.effort?.supported_levels || []).join(" / "),
        effortChange, scope,
      }),
      "model"
    );
  }

  // ── /effort ──
  if (name === "effort") {
    const prof = engineProfile(getEngineName());
    const levels = effortLevelsOf(cur, P);
    const dflt = cur && cur.effort && cur.effort.default_level;
    if (!arg) {
      const lines = levels.map((l) =>
        `${l === curEff ? "**▸** " : "　　"}\`${l}\`` + (l === dflt ? L("　（模型默认）") : "")).join("\n");
      return reply(
        L("当前模型 **{model}** 的思考强度：**{effort}**\n\n{lines}\n\n用法：`/effort <level>`\n\n> 档位越高思考越久、通常质量越好。实测首字延迟：`low` ≈ 0.9s，`max` ≈ 2.3s。", {
          model: curId || L("默认"), effort: curEff || L("(未设置)"), lines,
        }),
        "effort"
      );
    }
    const t = arg.toLowerCase().trim();
    if (levels.includes(t)) {
      const cr = commit({ effort: t });
      if (cr !== true) return staleReply("effort", cr);
      return reply(L("思考强度已设为 **{effort}**（模型 {model}）。\n\n下一条消息生效{scope}。", { effort: t, model: curId || L("默认"), scope }), "effort");
    }
    const alias = resolveEffortAlias(t, levels, !prof.supportsFullEffortAliases);
    if (alias) {
      const cr = commit({ effort: alias });
      if (cr !== true) return staleReply("effort", cr);
      return reply(L("`{arg}` 不是 {model} 的档位，已就近设为 **{alias}**。\n\n该模型支持：{levels}", {
        arg, model: curId || L("默认模型"), alias, levels: join(levels.map((l) => "`" + l + "`")),
      }), "effort");
    }
    return reply(L("`{arg}` 不是有效档位。**{model}** 支持：{levels}", {
      arg, model: curId || L("默认模型"), levels: join(levels.map((l) => "`" + l + "`")),
    }), "effort");
  }

  return reply(L("未知命令 /{name}", { name }), name);
}
