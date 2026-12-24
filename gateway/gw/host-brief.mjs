// ─────────────────────────────────────────────────────────────────────
//  host-brief.mjs —— 双引擎共享中性静态 Android 宿主说明（L0 零内部出边）
//
//  硬约束（Stage 4A [20] / Stage 4B [35]）：
//    · 纯函数、零内部依赖、零每轮动态事实（不附日期/硬件型号/实时内存/组件表/当前 cwd）
//    · 同引擎同语言输出完全确定，避免无谓抖动分片指纹与服务端 Prompt Cache
//    · HachiNeo (agy) 与 Codnexture (codex) 各自独立模板，绝不串台
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";

export const HOST_BRIEF_VERSION = 1;

const CODEX_DEFAULT_SHARED = "/sdcard/codnexture";

const sanitizePath = (s, maxLen = 180) => String(s || "")
  .replace(/[\u0000-\u001f\u007f\u2028\u2029]+/g, "")
  .trim()
  .slice(0, maxLen);

const normLocale = (locale) => (String(locale || "zh").trim().toLowerCase().startsWith("en") ? "en" : "zh");

const sha256Hex = (s) => crypto.createHash("sha256").update(String(s || "")).digest("hex");

function buildCodexBriefText({ locale = "zh", workspace = "", sharedDir = "", includeRuntimeSkillHint = false } = {}) {
  const ws = sanitizePath(workspace || "/workspace", 180) || "/workspace";
  const shared = sanitizePath(sharedDir || CODEX_DEFAULT_SHARED, 180) || CODEX_DEFAULT_SHARED;
  const skillHintZh = includeRuntimeSkillHint ? "遇到设备特有问题或选择本机工具时，按需查运行时说明，不猜已装模块。" : "遇到设备特有问题时按需核实本机工具，不猜已装模块。";
  const skillHintEn = includeRuntimeSkillHint ? "Consult the runtime skill on demand for device-specific issues or local tools; do not guess installed modules." : "Verify local tools on demand for device-specific issues; do not guess installed modules.";
  if (normLocale(locale) === "en") {
    return [
      "[Codnexture Android Environment]",
      `1. Runtime boundary: Non-root Android aarch64 (native Termux toolchain, not desktop Linux/proot). Use the app-private workspace (${ws}) for builds, symlinks, dependency installs, and execution; use shared storage (${shared}) only for import/delivery (never run npm install, symlinks, or builds there); use $TMPDIR for temp files (/tmp is not writable).`,
      `2. Safety & toolchain rules: Install system packages with pkg install (never sudo apt). C/C++ uses dynamic linking (no -static) and -mcpu=native+nosve instead of -march=native. Estimate parallel build jobs with cc-mem jobs. Wrap SIGSYS failures with enosys-run. Use priv for system commands (Shizuku uid 2000 cannot read app-private paths; copy scripts to shared storage first). ${skillHintEn}`,
      "3. File delivery: Provide clickable absolute paths for local deliverables; prefer direct preview for static HTML before starting a server.",
    ].join("\n");
  }
  return [
    "【Codnexture Android 环境说明】",
    `1. 运行边界：非 Root Android aarch64（原生 Termux 工具链，非桌面 Linux/proot）。工作区（${ws}）可编译、建软链、装依赖并运行；共享存储（${shared}）仅作导入与文件交付，严禁在共享存储执行 npm install、建软链或编译运行；临时文件用 $TMPDIR（/tmp 不可写）。`,
    `2. 防炸铁律：装包用 pkg install（勿用 sudo apt）；C/C++ 默认动态链接勿加 -static，勿用 -march=native（改用 -mcpu=native+nosve）；重编译并行数先查 cc-mem jobs；遇 SIGSYS 包一层 enosys-run；需系统命令走 priv（Shizuku uid 2000 不可见应用私有目录，脚本须先拷到共享目录）。${skillHintZh}`,
    "3. 交付约定：交付本机文件时给出可点击的绝对路径，静态 HTML 优先直接预览，确需后端或 HTTP 特性时再启服务。",
  ].join("\n");
}

function buildAgyBriefText({ locale = "zh", includeRuntimeSkillHint = false } = {}) {
  const runtimeLineZh = includeRuntimeSkillHint
    ? "\n选择本机工具或排查 Android 运行异常时，可按需查 hachineo-runtime。"
    : "";
  const runtimeLineEn = includeRuntimeSkillHint
    ? "\nConsult the hachineo-runtime skill on demand when picking local tools or diagnosing Android runtime issues."
    : "";
  if (normLocale(locale) === "en") {
    return [
      "[HachiNeo Local Environment]",
      "This device is non-root Android arm64 with a native Termux toolchain. Use the app-private workspace for dependency installs, symlinks, compilation, and execution; use shared storage only for import and delivery; use $TMPDIR for temporary files.",
      "When specialized tools are needed, verify candidate commands and providers first. If a devkit module or component is missing, suggest installing it in Extensions; use pkg for standard system packages (never sudo). Verify hardware and versions directly.",
      "Use dynamic linking and the compiler default target for C/C++ (never -static or -march=native). Estimate parallel build jobs with cc-mem jobs before heavy compiles.",
      "Use only currently open and authorized device tools; priv shell identity cannot read app-private directories.",
      `Make primary local deliverables clickable with absolute paths. Static HTML can be previewed directly; start a server only when backend or HTTP features are required.${runtimeLineEn}`,
    ].join("\n");
  }
  return [
    "【HachiNeo 本机环境】",
    "本机是非 Root Android arm64，使用原生 Termux 工具链。安装依赖、建软链、编译和运行用应用私有工作区；共享存储只用于导入与交付。临时文件用 $TMPDIR。",
    "需要专用工具时，先核实候选命令与可用来源。缺少工具包模块或组件时提示用户在“扩展”安装；普通系统包按需用 pkg，不用 sudo。硬件和版本以实测为准。",
    "本机 C/C++ 用动态链接和编译器默认目标，不加 -static 或 -march=native。重编译前用 cc-mem jobs 估算并行数。",
    "设备操作只用当前开放且已授权的工具；priv 的 shell 身份看不到应用私有目录。",
    `交付本机文件时让主要产物可点开，路径目标用绝对路径。静态 HTML 可直接预览，确需后端或 HTTP 特性时再启动服务。${runtimeLineZh}`,
  ].join("\n");
}

export const HOST_BRIEF_TEMPLATES = Object.freeze({
  codex: "codnexture-chat-v1",
  agy: "hachineo-chat-v1",
});

/**
 * 构造静态、确定、零动态事实抖动的宿主环境短说明及元数据摘要。
 * @returns {{ templateId: string, version: number, locale: string, engine: string, purpose: string, digest: string, text: string }}
 */
export function getHostBrief({
  engine = "agy",
  locale = "zh",
  purpose = "chat",
  workspace = "",
  sharedDir = "",
  includeRuntimeSkillHint = false,
} = {}) {
  const normEngine = String(engine || "agy").trim().toLowerCase() === "codex" ? "codex" : "agy";
  const loc = normLocale(locale);
  const templateId = HOST_BRIEF_TEMPLATES[normEngine];
  const text = normEngine === "codex"
    ? buildCodexBriefText({ locale: loc, workspace, sharedDir, includeRuntimeSkillHint })
    : buildAgyBriefText({ locale: loc, workspace, sharedDir, includeRuntimeSkillHint });
  return {
    templateId,
    version: HOST_BRIEF_VERSION,
    locale: loc,
    engine: normEngine,
    purpose: String(purpose || "chat"),
    digest: sha256Hex(`${templateId}|v${HOST_BRIEF_VERSION}|${loc}|${text}`).slice(0, 24),
    text,
  };
}
