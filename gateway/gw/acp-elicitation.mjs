// ─────────────────────────────────────────────────────────────────────
//  acp-elicitation.mjs —— ACP 表单提问（elicitation/create）与原生 AskUserQuestion 双向转换
//  说明：纯函数 L0 模块，无外部或上层依赖；供 acp.mjs 接收 agy 提问表单并回传答案。
// ─────────────────────────────────────────────────────────────────────

const BOOL_TRUE_WORDS = new Set(["true", "yes", "y", "1", "是", "はい", "예", "oui", "sí", "si", "да", "ya", "نعم"]);
const BOOL_FALSE_WORDS = new Set(["false", "no", "n", "0", "否", "いいえ", "아니오", "non", "нет", "tidak", "لا"]);

function extractOptions(schema) {
  if (!schema || typeof schema !== "object") return [];
  const rawList = Array.isArray(schema.oneOf) ? schema.oneOf
    : Array.isArray(schema.anyOf) ? schema.anyOf
    : null;
  if (rawList) {
    const out = [];
    for (const item of rawList) {
      if (!item || typeof item !== "object") continue;
      const val = item.const !== undefined ? item.const
        : (Array.isArray(item.enum) && item.enum.length ? item.enum[0] : undefined);
      if (val === undefined) continue;
      const label = String(item.title ?? val).trim();
      if (!label) continue;
      out.push({ label, description: String(item.description || "").trim(), value: val });
    }
    if (out.length) return out;
  }
  if (Array.isArray(schema.enum) && schema.enum.length) {
    const names = Array.isArray(schema.enumNames) ? schema.enumNames : null;
    return schema.enum.map((val, idx) => ({
      label: String((names && names[idx] != null ? names[idx] : val) ?? "").trim(),
      description: "",
      value: val,
    })).filter((o) => o.label);
  }
  return [];
}

function splitMultiLabels(raw, labels) {
  const text = String(raw || "").trim();
  if (!text) return [];
  if (!labels.length) return text.split(/\s*,\s*/).filter(Boolean);
  const sorted = [...labels].sort((a, b) => b.length - a.length);
  const out = [];
  let rest = text;
  while (rest.length) {
    rest = rest.replace(/^,\s*/, "");
    if (!rest) break;
    const hit = sorted.find((lbl) => rest === lbl || rest.startsWith(lbl + ","));
    if (hit) {
      out.push(hit);
      rest = rest.slice(hit.length);
    } else {
      const idx = rest.indexOf(",");
      if (idx < 0) {
        out.push(rest.trim());
        break;
      }
      const part = rest.slice(0, idx).trim();
      if (part) out.push(part);
      rest = rest.slice(idx + 1);
    }
  }
  return out.filter(Boolean);
}

function coerceScalar(text, type) {
  if (type === "boolean") {
    const low = text.toLowerCase();
    if (BOOL_TRUE_WORDS.has(low)) return true;
    if (BOOL_FALSE_WORDS.has(low)) return false;
    return text;
  }
  if (type === "integer" || type === "number") {
    const n = Number(text);
    return Number.isFinite(n) ? (type === "integer" ? Math.trunc(n) : n) : text;
  }
  return text;
}

/** 将 ACP elicitation/create 参数转为 HachiNeo 原生 PermAskFormView 消费的 questions[] 与字段映射表 */
export function elicitationSchemaToAskInput(params, opts = {}) {
  const labelsOpt = opts?.labels && typeof opts.labels === "object" ? opts.labels : {};
  const yesLabel = String(labelsOpt.yes || "是").trim() || "是";
  const noLabel = String(labelsOpt.no || "否").trim() || "否";
  const fallbackQuestion = String(labelsOpt.fallbackQuestion || "请补充回答").trim() || "请补充回答";

  const message = String(params?.message || "").trim();
  const schema = params?.requestedSchema || params?.schema || null;
  const requiredSet = new Set(Array.isArray(schema?.required) ? schema.required.map((k) => String(k)) : []);
  const props = schema && typeof schema.properties === "object" && schema.properties && !Array.isArray(schema.properties)
    ? Object.entries(schema.properties)
    : [];

  const questions = [];
  const fields = [];
  const usedQuestions = new Set();

  for (const [propKey, propSchema] of props) {
    if (!propSchema || typeof propSchema !== "object") continue;
    const rawTitle = String(propSchema.title || "").trim();
    const rawDesc = String(propSchema.description || "").trim();
    const baseLabel = rawTitle || rawDesc || propKey;
    let qText = baseLabel;
    if (props.length === 1 && message) {
      if (!rawTitle || rawTitle === propKey || message.includes(baseLabel)) {
        qText = message;
      } else if (!baseLabel.includes(message)) {
        qText = `${message}\n${baseLabel}`;
      }
    } else if (props.length > 1 && questions.length === 0 && message && !baseLabel.includes(message)) {
      // Android PermAskFormView 仅渲染 questions[] 标题：把表单总说明附到首题上方，避免多字段场景完全丢失上下文
      qText = `${message}\n${baseLabel}`;
    }
    if (usedQuestions.has(qText)) qText = `${qText} (${propKey})`;
    usedQuestions.add(qText);

    const type = String(propSchema.type || "string").toLowerCase();
    const itemType = type === "array" ? String(propSchema.items?.type || "string").toLowerCase() : "";
    const required = requiredSet.has(propKey);
    const hasDefault = Object.prototype.hasOwnProperty.call(propSchema, "default") && propSchema.default !== undefined;
    const defaultValue = hasDefault ? propSchema.default : undefined;

    let multiSelect = false;
    let optSpecs = [];
    if (type === "array") {
      multiSelect = true;
      optSpecs = extractOptions(propSchema.items);
    } else if (type === "boolean") {
      optSpecs = [
        { label: yesLabel, description: "", value: true },
        { label: noLabel, description: "", value: false },
      ];
    } else {
      optSpecs = extractOptions(propSchema);
    }

    const valueByLabel = new Map();
    const labels = [];
    const options = optSpecs.map((o) => {
      valueByLabel.set(o.label, o.value);
      labels.push(o.label);
      return { label: o.label, ...(o.description ? { description: o.description } : {}) };
    });

    questions.push({
      question: qText,
      header: propKey,
      multiSelect,
      options,
      ...(rawTitle && rawDesc && rawDesc !== rawTitle ? { description: rawDesc } : {}),
      ...(required ? { required: true } : {}),
      ...(hasDefault ? { default: defaultValue } : {}),
    });
    fields.push({
      propKey,
      question: qText,
      title: baseLabel,
      type,
      itemType,
      multiSelect,
      required,
      hasDefault,
      defaultValue,
      valueByLabel,
      labels,
    });
  }

  if (!questions.length) {
    const qText = message || fallbackQuestion;
    questions.push({ question: qText, header: "response", multiSelect: false, options: [] });
    fields.push({
      propKey: "response",
      question: qText,
      title: qText,
      type: "string",
      itemType: "",
      multiSelect: false,
      required: false,
      hasDefault: false,
      defaultValue: undefined,
      valueByLabel: new Map(),
      labels: [],
    });
  }

  return {
    input: {
      ...(message ? { message } : {}),
      questions,
    },
    fields,
  };
}

/** 将 PermAskFormView 回传的 answers（{ question: answerText }）还原为 ACP requestedSchema 类型化对象 */
export function askAnswersToElicitationContent(answers, fields) {
  const out = {};
  const map = (answers && typeof answers === "object" && !Array.isArray(answers)) ? answers : {};
  for (const field of fields || []) {
    let raw = map[field.question];
    if (raw === undefined && field.title) raw = map[field.title];
    if (raw === undefined) raw = map[field.propKey];

    const text = raw == null ? "" : String(raw).trim();
    if (!text) {
      if (field.hasDefault) out[field.propKey] = field.defaultValue;
      continue;
    }

    if (field.multiSelect) {
      const parts = splitMultiLabels(text, field.labels || []);
      out[field.propKey] = parts.map((p) => (
        field.valueByLabel?.has(p) ? field.valueByLabel.get(p) : coerceScalar(p, field.itemType || "string")
      ));
      continue;
    }
    if (field.valueByLabel?.has(text)) {
      out[field.propKey] = field.valueByLabel.get(text);
      continue;
    }
    out[field.propKey] = coerceScalar(text, field.type);
  }
  return out;
}

/** 检查已还原的表单答案是否缺少 schema.required 声明的必填字段，返回缺失项标题列表 */
export function findMissingRequiredFields(content, fields) {
  const missing = [];
  const obj = (content && typeof content === "object" && !Array.isArray(content)) ? content : {};
  for (const field of fields || []) {
    if (!field?.required) continue;
    if (!Object.prototype.hasOwnProperty.call(obj, field.propKey)) {
      missing.push(field.title || field.propKey);
      continue;
    }
    const v = obj[field.propKey];
    if (v === undefined || v === null || (typeof v === "string" && !v.trim()) || (Array.isArray(v) && v.length === 0)) {
      missing.push(field.title || field.propKey);
    }
  }
  return missing;
}

/** 处理 agy acp 发起的 elicitation/create 回调，复用 askPermission 推送原生提问卡片 */
export async function handleAcpElicitation(params, { askPermission, run, log, bumpPending, labels, formatMissingRequired }) {
  const mode = String(params?.mode || "form").toLowerCase();
  if (mode !== "form") {
    log?.(`[agy-acp] 暂不支持非表单提问模式 elicitation(${mode})，返回 decline`);
    return { action: "decline" };
  }
  if (!askPermission) return { action: "decline" };
  const { input, fields } = elicitationSchemaToAskInput(params, { labels });
  const validateAnswers = ({ answers, content } = {}) => {
    const resolved = (content && typeof content === "object" && !Array.isArray(content))
      ? content
      : askAnswersToElicitationContent(answers, fields);
    const missing = findMissingRequiredFields(resolved, fields);
    if (!missing.length) return "";
    return typeof formatMissingRequired === "function"
      ? formatMissingRequired(missing)
      : `请先填写必填项：${missing.join("、")}`;
  };

  bumpPending?.(1);
  let decision;
  try {
    decision = await askPermission({
      tool: "ask_question",
      rawName: "elicitation/create",
      rawTitle: String(params?.message || "ask_question"),
      reason: String(params?.message || "").trim(),
      kind: "elicitation",
      toolCallId: String(params?.elicitationId || ""),
      input,
      options: [],
      hasAlways: false,
      supportsAnswers: true,
      validateAnswers,
    });
  } finally {
    bumpPending?.(-1);
  }
  if (decision && decision.behavior === "allow") {
    const content = (decision.content && typeof decision.content === "object" && !Array.isArray(decision.content))
      ? decision.content
      : askAnswersToElicitationContent(decision.answers, fields);
    return { action: "accept", content };
  }
  if (decision?.interrupt && run) {
    const wasAborted = run.aborted;
    run.aborted = true;
    if (!wasAborted) {
      try { run.cancelAcp?.(); } catch { /* 取消过程中子进程可能已退出 */ }
    }
    return { action: "cancel" };
  }
  return { action: "decline" };
}
