// 文件全路径提醒：模型常只写「index.html」「game/main.js」，界面只认绝对路径，用户点不开、预览不了。
// 照建档的路子分两层：常驻规则在系统提示里（previewHint，带上当前目录举例）；
// 一轮结束时核对：这一轮写过 / 改过的文件，回复里只提了名字、没写全路径的，记下来，
// 下一条用户消息带一段提醒递进去（放用户消息里模型才照做，见建档的经验）。原生块层另有兜底（ui-blocks.js 的 noteWrote / wroteMap）。
import path from "node:path";

const WRITE_TOOLS = new Set([
  "Write", "Edit", "MultiEdit", "NotebookEdit",
  "write_file", "edit_file", "replace_file_content", "multi_replace_file_content",
  "ApplyPatch", "apply_patch", "FileChange", "file_change",
]);
const NOTES = new Map();          // sessionId → 下一轮要带的文件全路径提醒
const HISTORY_NOTES = new Map();  // sessionId → 下一轮要带的分叉/撤回历史对齐提醒（独立于 NOTES，避免被 settlePathNote 清掉）
const HISTORY_NOTES_MAX = 500;

// 与 ui-blocks.js 的 CODE_WROTE_RE / WROTE_RE 保持同一套自动链接口径（classic 脚本不可跨层 import，保持同步规则）
const CODE_WROTE_RE = /^((?:\.\/)?[\w.\-\u4e00-\u9fff]+(?:\/[\w.\-\u4e00-\u9fff]+)*\.[A-Za-z0-9]{1,8})(:\d+(?::\d+)?)?$/;
const PLAIN_WROTE_RE = /(^|[\s(（【「《\[:：,，、;'"*“‘])((?:\.\/)?[\w.\-\u4e00-\u9fff]+(?:\/[\w.\-\u4e00-\u9fff]+)*\.[A-Za-z0-9]{1,8})(:\d+(?::\d+)?)?(?=$|[\s)）】」》\]:：,，、;'"*”’。！？!?&]|\.(?:$|\s))/g;
const WROTE_BAD_PATH_RE = /["'<>&`\u0000-\u001f]/;

/** 构建与 ui-blocks.js noteWrote() 一致的无歧义尾缀映射：同名冲突置 null，供 lazy() 判定原生渲染器是否已自动生成可点链接 */
function buildWroteMap(files) {
  const map = Object.create(null);
  for (const p of files) {
    if (typeof p !== "string" || !p.startsWith("/") || WROTE_BAD_PATH_RE.test(p)) continue;
    const parts = p.split("/").filter(Boolean);
    for (let i = parts.length - 1; i >= Math.max(1, parts.length - 4); i--) {
      const k = parts.slice(i).join("/");
      map[k] = (Object.prototype.hasOwnProperty.call(map, k) && map[k] !== p) ? null : p;
    }
  }
  return map;
}

function wroteOf(map, raw) {
  if (!map || !raw) return null;
  const k = String(raw).replace(/^\.\//, "");
  if (!k || !Object.prototype.hasOwnProperty.call(map, k)) return null;
  return typeof map[k] === "string" && map[k] ? map[k] : null;
}

/** 扫描文本中真正能被 ui-blocks.js 自动生成可点链接的目标绝对路径集合（同步支持行内代码、普通文本与 :line/:line:col） */
function collectAutoLinkedFiles(text, wroteMap) {
  const linked = new Set();
  if (!text) return linked;
  const plain = text.replace(/`([^`\r\n]+)`/g, (_full, inner) => {
    const m = CODE_WROTE_RE.exec(inner.trim());
    if (m) {
      const target = wroteOf(wroteMap, m[1]);
      if (target) linked.add(target);
    }
    return " ";
  });
  PLAIN_WROTE_RE.lastIndex = 0;
  let m;
  while ((m = PLAIN_WROTE_RE.exec(plain)) !== null) {
    const target = wroteOf(wroteMap, m[2]);
    if (target) linked.add(target);
  }
  return linked;
}

/** 回复中是否已包含指向目标绝对路径 f 的显式 Markdown 链接或 file:// 链接 */
function hasExplicitLinkTo(text, f) {
  if (!text || !f) return false;
  if (text.includes(f)) return true;
  const enc = encodeURI(f);
  if (enc !== f && text.includes(enc)) return true;
  return false;
}

/** 一轮的观察者：feed / feedDelta 喂 ACP / Codex 翻译后的助手与工具事件（同时兼容 agy / Codex / 历史 Claude 写工具名），收尾由 settlePathNote 调 lazy() 核对 */
export function pathWatch() {
  const files = new Set();
  const addPath = (p) => { if (typeof p === "string" && p.startsWith("/")) files.add(p); };
  let text = "";
  let inDelta = false;
  return {
    feed(ev) {
      if (ev.type !== "assistant" || ev.parent_tool_use_id || ev.isSidechain || !Array.isArray(ev.message?.content)) return;
      for (const c of ev.message.content) {
        if (c?.type === "tool_use") {
          inDelta = false;
          const base = String(c.name || "").trim().replace(/^run\s+/i, "").replace(/\s*\([^)]+\)$/, "").trim();
          if (WRITE_TOOLS.has(base) && c.input && typeof c.input === "object") {
            addPath(c.input.file_path || c.input.notebook_path || c.input.Path || c.input.TargetFile || c.input.AbsolutePath || c.input.path);
            if (Array.isArray(c.input.files)) for (const fp of c.input.files) addPath(fp);
            if (Array.isArray(c.input.changes)) {
              for (const ch of c.input.changes) addPath(ch && typeof ch === "object" ? (ch.path || ch.filePath) : ch);
            }
          }
        } else if (c?.type === "text" && c.text) {
          inDelta = false;
          text += "\n" + c.text;
        }
      }
    },
    /** 流式 text_delta 连续拼接（不插换行），避免被拆在两片里的绝对路径误判成只写了文件名 */
    feedDelta(chunk) {
      if (!chunk) return;
      if (!inDelta) { text += "\n"; inDelta = true; }
      text += String(chunk);
    },
    /** 仅上报回复中提到但原生渲染器无法自动生成可点链接的文件（如错前缀、同名歧义、无扩展名、紧贴汉字缺边界或超 4 级相对路径）：[{ file, said }] */
    lazy() {
      const wroteMap = buildWroteMap(files);
      const autoLinked = collectAutoLinkedFiles(text, wroteMap);
      const out = [];
      for (const f of files) {
        if (hasExplicitLinkTo(text, f) || autoLinked.has(f)) continue;
        const parts = f.split("/").filter(Boolean);
        let unresolvedSaid = "";
        for (let i = Math.max(1, parts.length - 4); i <= parts.length - 1; i++) {
          const said = parts.slice(i).join("/");
          const esc = said.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
          const re = new RegExp(`(^|[^\\w/.-])((?:\\.\\/)?(?:[A-Za-z0-9_.-]+\\/)*${esc})(?![A-Za-z0-9_/-]|\\.[A-Za-z0-9_])`);
          const m = re.exec(text);
          if (m) { unresolvedSaid = m[2]; break; }
        }
        if (unresolvedSaid) out.push({ file: f, said: unresolvedSaid });
      }
      return out;
    },
  };
}

/** 收尾时调：有未能自动链接的相对路径或歧义文件名就给这个会话记一条，下一轮带上；这一轮写对了就清掉旧的 */
export function settlePathNote(sid, watch) {
  if (!sid || !watch) return;
  const lz = watch.lazy();
  if (!lz.length) { NOTES.delete(sid); return; }
  const eg = lz.slice(0, 3).map((x) => `${x.said} → ${x.file}`).join("; ");
  NOTES.set(sid, `Path note: your last reply mentioned files without a linkable path (${eg}). Relative or ambiguous file names may not open or preview reliably in this app, and the user can't see your working directory. Whenever you mention a file, write its whole path starting with /.`);
}

/** 起一轮时取（取了就清）：没有就是空串 */
export function takePathNote(sid) {
  if (!sid || !NOTES.has(sid)) return "";
  const n = NOTES.get(sid); NOTES.delete(sid); return n;
}

/** 这一轮没送到模型：取走的放回去（这期间又记了新的就以新的为准） */
export function putPathNote(sid, n) {
  if (sid && n && !NOTES.has(sid)) NOTES.set(sid, n);
}

/** 写入一次性历史对齐提醒（如 AGY 历史分叉截断或按轮撤回后告知模型丢弃后续上下文） */
export function putHistorySyncNote(sid, n) {
  if (!sid || !n) return;
  HISTORY_NOTES.delete(sid);
  HISTORY_NOTES.set(sid, String(n));
  if (HISTORY_NOTES.size > HISTORY_NOTES_MAX) {
    HISTORY_NOTES.delete(HISTORY_NOTES.keys().next().value);
  }
}

/** 起一轮时取走历史对齐提醒（取了就清） */
export function takeHistorySyncNote(sid) {
  if (!sid || !HISTORY_NOTES.has(sid)) return "";
  const n = HISTORY_NOTES.get(sid);
  HISTORY_NOTES.delete(sid);
  return n;
}

/** 撤销撤回等操作时清除尚未消费的历史对齐提醒 */
export function clearHistorySyncNote(sid) {
  if (sid) HISTORY_NOTES.delete(sid);
}

/** 常驻规则：带上当前目录举例，模型对「全路径」才有概念 */
export function previewHint(cwd) {
  const eg = path.join(cwd || "/workspace", "index.html");
  return "In this app, file paths you mention in a reply are tappable and open in a file viewer, where .html files render as a live preview (relative CSS, JS and images load, and it reloads when the file changes). " +
    `Only full absolute paths are tappable: whenever you mention a file you created or changed, write its whole path starting with / (for example \`${eg}\`), never just a file name or a path relative to your working directory — the user doesn't see your working directory. ` +
    "Write the path as plain text (inline code is fine); don't wrap it in a Markdown link or a file:// URL — the app turns it into a link itself. " +
    "For a static web page or browser game, write the file and give the user its full path instead of starting a local web server; start a server only when the page needs a backend.";
}
