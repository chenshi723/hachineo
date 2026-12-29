/* global Terminal, FitAddon */
(() => {
  'use strict';
  const screen = document.getElementById('screen');
  const keys = document.getElementById('keys');
  const textview = document.getElementById('textview');
  const tvHint = document.getElementById('tv-hint');
  const tvCopy = document.getElementById('tv-copy');
  const tvClose = document.getElementById('tv-close');
  const tvPre = document.getElementById('tv-pre');
  const FONT_KEY = 'cc.termFontSize';
  const MIN_FONT_SIZE = 8;
  const MAX_FONT_SIZE = 28;
  const DEFAULT_FONT_SIZE = 13;
  function clampFontSize(raw) {
    if (raw === null || raw === undefined || typeof raw === 'boolean') return null;
    if (typeof raw === 'string' && !raw.trim()) return null;
    const n = Number(raw);
    if (!Number.isFinite(n)) return null;
    return Math.max(MIN_FONT_SIZE, Math.min(MAX_FONT_SIZE, Math.round(n)));
  }
  function readFontSize() {
    try {
      const n = clampFontSize(globalThis.localStorage?.getItem(FONT_KEY));
      if (n !== null) return n;
    } catch { /* localStorage 不可用时回退默认字号 */ }
    return DEFAULT_FONT_SIZE;
  }
  function saveFontSize(n) {
    try { globalThis.localStorage?.setItem(FONT_KEY, String(n)); }
    catch { /* localStorage 不可用时忽略 */ }
  }
  const state = {
    port: null, current: null, surfaces: new Map(), fontSize: readFontSize(),
    ctrl: false, alt: false, tvCut: false,
    text: {}, theme: {}, fitTimer: 0,
  };
  const RETAINED = 8;
  const INPUT_LIMIT = 64 * 1024;
  const encoder = new TextEncoder();
  const CLIP_SVG = '<svg viewBox="0 0 24 24"><rect x="8" y="3" width="8" height="4" rx="1"/><path d="M8 5H6a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7a2 2 0 0 0-2-2h-2"/></svg>';

  function post(type, fields = {}) {
    if (state.port) state.port.postMessage(JSON.stringify({ type, generation: state.current?.generation, ...fields }));
  }

  function current(binding) { return state.current === binding && !document.hidden; }

  function activate({ id, generation, alive, writable }) {
    detach();
    if (typeof id !== 'string' || !/^[0-9a-z]{1,40}$/.test(id) || !Number.isSafeInteger(generation)) return;
    const surface = surfaceFor(id);
    if (surface.xt.options.fontSize !== state.fontSize) surface.xt.options.fontSize = state.fontSize;
    surface.node.hidden = false;
    keys.hidden = false;
    state.current = { surface, generation, writable: alive && writable === true, sentSize: '', fitted: false,
      connected: false, frame: null };
    setWritable(state.current.writable);
    if (typeof surface.fit?.fit === 'function' && screen.clientWidth && screen.clientHeight) {
      try { surface.fit.fit(); } catch { /* 视图未完成布局时由 scheduleFit 补齐 */ }
    }
    scheduleFit();
    if (state.current.writable) {
      requestAnimationFrame(() => { if (state.current?.surface === surface) surface.xt.focus(); });
    }
    post(surface.ended ? 'exit' : 'subscribe');
  }

  function attachScrubber(surface) {
    const bar = document.createElement('div');
    bar.className = 'term-sb none';
    bar.innerHTML = '<i></i>';
    const th = bar.firstChild;
    surface.node.append(bar);
    let H = 0, h = 0, top = 0, drag = null, raf = 0;
    const span = () => { const b = surface.xt.buffer.active; return { max: Math.max(0, b.length - surface.xt.rows), y: b.viewportY, len: b.length }; };
    const place = t => { top = t; th.style.transform = `translateY(${t}px)`; };
    const paint = measure => {
      if (measure || !H) H = surface.node.clientHeight;
      const { max, y, len } = span();
      bar.classList.toggle('none', max <= 0 || !H);
      if (max <= 0 || !H) return;
      const nh = Math.max(44, Math.round(H * surface.xt.rows / len));
      if (nh !== h) { h = nh; th.style.height = h + 'px'; }
      if (!drag) place(Math.round((H - h) * y / max));
    };
    surface.sbPaint = measure => { if (raf) return; raf = requestAnimationFrame(() => { raf = 0; paint(measure); }); };
    surface.xt.onScroll(() => surface.sbPaint());
    surface.xt.onWriteParsed(() => surface.sbPaint());
    const move = e => {
      if (!drag) return;
      const room = H - h, t = Math.min(room, Math.max(0, e.clientY - drag.y0 - drag.off));
      place(t);
      surface.xt.scrollToLine(Math.round(span().max * (room > 0 ? t / room : 0)));
    };
    bar.addEventListener('pointerdown', e => {
      if (bar.classList.contains('none')) return;
      e.preventDefault(); e.stopPropagation();
      try { bar.setPointerCapture(e.pointerId); } catch {}
      paint(true);
      const y0 = bar.getBoundingClientRect().top, at = e.clientY - y0;
      drag = { y0, off: at >= top && at <= top + h ? at - top : h / 2 };
      bar.classList.add('drag');
      move(e);
    });
    bar.addEventListener('pointermove', move);
    const done = () => { if (!drag) return; drag = null; bar.classList.remove('drag'); paint(); };
    for (const ev of ['pointerup', 'pointercancel', 'lostpointercapture']) bar.addEventListener(ev, done);
  }

  function surfaceFor(id) {
    let surface = state.surfaces.get(id);
    if (surface) {
      state.surfaces.delete(id);
      state.surfaces.set(id, surface);
      return surface;
    }
    if (state.surfaces.size >= RETAINED) drop(state.surfaces.keys().next().value);
    const node = document.createElement('div');
    node.className = 'term';
    screen.append(node);
    const xt = new Terminal({
      fontSize: state.fontSize,
      fontFamily: "'CC Mono', ui-monospace, 'Droid Sans Mono', 'Noto Sans Mono CJK SC', monospace",
      theme: state.theme, scrollback: 5000, cursorBlink: true, allowProposedApi: false, disableStdin: true,
      macOptionIsMeta: true, convertEol: false,
      linkHandler: { activate: () => {}, allowNonHttpProtocols: false },
    });
    const fit = new FitAddon.FitAddon();
    xt.loadAddon(fit);
    xt.open(node);
    surface = { id, node, xt, fit, seen: undefined, ended: false, pending: '', timer: 0, sbPaint: () => {} };
    attachScrubber(surface);
    state.surfaces.set(id, surface);
    xt.onData(data => {
      const binding = state.current;
      if (binding?.surface === surface) input(binding, modifiers(data));
    });
    node.addEventListener('paste', e => {
      e.preventDefault();
      e.stopImmediatePropagation();
      const binding = state.current;
      if (binding?.surface === surface) paste(binding, e.clipboardData?.getData('text/plain') || '');
    }, true);
    return surface;
  }

  function drop(id) {
    const surface = state.surfaces.get(id);
    if (!surface) return;
    if (state.current?.surface === surface) detach();
    clearTimeout(surface.timer);
    surface.xt.dispose();
    surface.node.remove();
    state.surfaces.delete(id);
  }

  function detach() {
    const binding = state.current;
    if (binding) cancelInput(binding);
    state.current = null;
    clearTimeout(state.fitTimer);
    state.fitTimer = 0;
    keys.hidden = true;
    textview.hidden = true;
    tkStop();
    resetModifiers();
    if (!binding) return;
    binding.surface.xt.blur();
    binding.surface.node.hidden = true;
  }

  function cancelInput(binding) {
    const surface = binding.surface;
    clearTimeout(surface.timer);
    surface.timer = 0;
    if (surface.pending) {
      surface.pending = '';
      post('inputLost', { generation: binding.generation });
    }
  }

  function waiting(binding) {
    binding.connected = false;
    cancelInput(binding);
    binding.frame = null;
  }

  function receiveFrame(binding, message) {
    const { serial, event, json, more } = message;
    const ack = accepted => post('frameAck', { generation: binding.generation, serial, accepted });
    if (state.current !== binding || binding.surface.ended || !Number.isSafeInteger(serial)
        || !['replay', 'o', 'exit'].includes(event) || typeof json !== 'string') { ack(false); return; }
    const frame = binding.frame ||= { event, size: 0, chunks: [] };
    frame.size += json.length;
    if (frame.event !== event || frame.size > 6 * 256 * 1024 + 1024) {
      binding.frame = null;
      ack(false);
      return;
    }
    frame.chunks.push(json);
    if (more) { ack(true); return; }
    binding.frame = null;
    const value = decode(frame.chunks.join(''));
    const { surface } = binding;
    if (event === 'replay') {
      const data = typeof value === 'string' ? value : value?.data;
      const total = value?.total;
      if (typeof data !== 'string' || (total !== undefined && (!Number.isSafeInteger(total) || total < data.length))) {
        ack(false);
        return;
      }
      replayOutput(surface, { data, total }, () => {
        if (state.current !== binding) { ack(false); return; }
        binding.connected = true;
        binding.sentSize = '';
        ack(true);
        scheduleFit();
      });
    } else if (event === 'o' && binding.connected && typeof value === 'string') {
      if (typeof surface.seen === 'number') surface.seen += value.length;
      surface.xt.write(value, () => ack(true));
    } else if (event === 'exit' && binding.connected) {
      ack(true);
      end(binding, Number.isInteger(value?.code) ? value.code : null);
    } else ack(false);
  }

  function replayOutput(surface, { data, total }, done) {
    const seen = surface.seen;
    surface.seen = total;
    if (typeof seen === 'number' && total >= seen && total - seen <= data.length) {
      if (total > seen) surface.xt.write(data.slice(-(total - seen)), done);
      else done();
    } else {
      const lost = typeof seen === 'number' ? total > seen : total > data.length;
      const fresh = seen === undefined || total === undefined;
      const reset = fresh ? '\x18\x1bc' : `\x18\x1b[?1049l\x1b[?1047l\x1b[?47l\x1b[!p\x1b[0m\x1b[r\x1b[${surface.xt.rows};1H`;
      surface.xt.write(reset + (fresh ? '' : '\r\n'.repeat(surface.xt.rows))
        + (lost ? `\x1b[2m${state.text.cut || ''}\x1b[0m\r\n` : '') + data, done);
    }
  }

  function end(binding, code = null) {
    if (state.current !== binding || binding.surface.ended) return;
    const { surface } = binding;
    cancelInput(binding);
    binding.connected = false;
    binding.frame = null;
    surface.ended = true;
    binding.writable = false;
    setWritable(false);
    if (state.text.exited) surface.xt.write(`\r\n\x1b[2m[${state.text.exited}${code === null ? '' : ` (${code})`}]\x1b[0m\r\n`);
    post('exit');
  }

  function decode(data) {
    try { return JSON.parse(data); }
    catch { return null; }
  }

  function input(binding, text) {
    if (!text || !current(binding) || !binding.writable || binding.surface.ended) return;
    if (!binding.connected) { post('inputLost'); return; }
    const surface = binding.surface;
    if (surface.pending.length + text.length > INPUT_LIMIT) { post('inputLost'); return; }
    surface.pending += text;
    if (!surface.timer) surface.timer = setTimeout(() => {
      surface.timer = 0;
      const pending = surface.pending;
      surface.pending = '';
      if (!pending || !current(binding) || !binding.connected) return;
      if (encoder.encode(pending).length <= INPUT_LIMIT) post('input', { text: pending });
      else post('inputLost');
    }, 12);
  }

  function cleanPaste(text) {
    const out = [];
    for (const ch of text) {
      out.push(ch);
      const n = out.length;
      if (ch !== '~' || n < 5 || !['0', '1'].includes(out[n - 2]) || out[n - 3] !== '0' || out[n - 4] !== '2') continue;
      if (out[n - 5] === '\x9b') out.length -= 5;
      else if (n >= 6 && out[n - 5] === '[' && out[n - 6] === '\x1b') out.length -= 6;
    }
    return out.join('');
  }

  function paste(binding, text) {
    if (!text || !current(binding)) return;
    if (text.length > INPUT_LIMIT || encoder.encode(text).length > INPUT_LIMIT - 12) { post('pasteTooLong'); return; }
    const clean = cleanPaste(text);
    if (clean) binding.surface.xt.paste(clean);
  }

  function scheduleFit() {
    if (state.fitTimer) return;
    state.fitTimer = setTimeout(() => {
      state.fitTimer = 0;
      const binding = state.current;
      if (!binding || !current(binding) || !screen.clientWidth || !screen.clientHeight) return;
      const { xt, fit } = binding.surface;
      const size = fit.proposeDimensions();
      if (!size || !Number.isFinite(size.cols) || !Number.isFinite(size.rows)) return;
      const cols = Math.min(500, size.cols), rows = Math.min(300, size.rows);
      if (cols < 20 || rows < 5) return;
      if (!binding.fitted || cols !== xt.cols || rows !== xt.rows) {
        binding.fitted = true;
        xt.resize(cols, rows);
        binding.surface.sbPaint(true);
      }
      const key = `${cols}x${rows}`;
      if (!binding.connected || !binding.writable || binding.sentSize === key) return;
      binding.sentSize = key;
      post('resize', { cols, rows });
    }, 100);
  }

  const buttons = [
    ['Esc', '\x1b'], ['Tab', '\t'], ['⌫', '\x7f'], ['Del', '\x1b[3~'], ['Ctrl', 'ctrl'], ['Alt', 'alt'],
    ['←', '\x1b[D'], ['↓', '\x1b[B'], ['↑', '\x1b[A'], ['→', '\x1b[C'],
    ['Home', '\x1b[H'], ['End', '\x1b[F'], ['PgUp', '\x1b[5~'], ['PgDn', '\x1b[6~'],
    ['|', '|'], ['~', '~'], ['/', '/'], ['-', '-'],
    ['clip', 'paste'], ['A−', 'smaller'], ['A+', 'larger'],
  ];
  const REPEAT_KEYS = new Set(['\x7f', '\x1b[3~', '\x1b[D', '\x1b[B', '\x1b[A', '\x1b[C']);
  let tkHold = null;
  function tkStop() { if (tkHold) { clearTimeout(tkHold.t); clearInterval(tkHold.iv); tkHold = null; } }

  const controlButtons = new Map();
  for (const [label, key] of buttons) {
    const button = document.createElement('button');
    button.type = 'button';
    if (label === 'clip') button.innerHTML = CLIP_SVG;
    else button.textContent = label;
    button.addEventListener('pointerdown', e => {
      e.preventDefault();
      tkStop();
      if (!REPEAT_KEYS.has(key)) return;
      const h = tkHold = { fired: false, iv: 0 };
      h.t = setTimeout(() => { h.fired = true; h.iv = setInterval(() => press(key), 60); press(key); }, 400);
    });
    button.addEventListener('mousedown', e => e.preventDefault());
    button.addEventListener('click', e => {
      if (e.isTrusted && tkHold && tkHold.fired) { tkStop(); return; }
      if (e.isTrusted) press(key);
    });
    keys.append(button);
    controlButtons.set(key, button);
  }
  for (const ev of ['pointerup', 'pointercancel', 'pointerleave']) keys.addEventListener(ev, tkStop);
  keys.addEventListener('contextmenu', e => e.preventDefault());

  function setWritable(writable) {
    state.current.surface.xt.options.disableStdin = !writable;
    for (const [key, button] of controlButtons) {
      button.hidden = !writable && key !== 'smaller' && key !== 'larger';
    }
  }

  function resetModifiers() {
    state.ctrl = state.alt = false;
    syncModifiers();
  }

  function syncModifiers() {
    for (const key of ['ctrl', 'alt']) controlButtons.get(key)?.setAttribute('aria-pressed', String(state[key]));
  }

  function modifiers(text) {
    if ((!state.ctrl && !state.alt) || (text.length > 1 && (!text.startsWith('\x1b') || text.startsWith('\x1b[200~')))) return text;
    const chord = Number(state.alt) * 2 + Number(state.ctrl) * 4 + 1;
    if (text.length === 1) {
      if (state.ctrl) {
        const code = text.toUpperCase().charCodeAt(0);
        if (code >= 64 && code <= 95) text = String.fromCharCode(code - 64);
        else if (text === ' ') text = '\x00';
        else if (text === '?') text = '\x7f';
        else if (text === '\x7f') text = '\b';
      }
      if (state.alt) text = '\x1b' + text;
    } else {
      const cursor = /^\x1b(?:\[|O)([ABCDHF])$/.exec(text);
      const fixed = /^\x1b\[([0-9]+)~$/.exec(text);
      if (cursor) text = `\x1b[1;${chord}${cursor[1]}`;
      else if (fixed) text = `\x1b[${fixed[1]};${chord}~`;
      else if (state.alt) text = '\x1b' + text;
    }
    resetModifiers();
    return text;
  }

  function applyFontSize(rawSize, notifyHost) {
    const next = clampFontSize(rawSize);
    if (next === null) return;
    const changed = next !== state.fontSize;
    state.fontSize = next;
    if (notifyHost) {
      saveFontSize(next);
      if (changed) post('fontSize', { size: next });
    }
    if (!changed) return;
    for (const surface of state.surfaces.values()) {
      if (surface.xt.options.fontSize !== next) surface.xt.options.fontSize = next;
      if (typeof surface.fit?.fit === 'function' && screen.clientWidth && screen.clientHeight) {
        try { surface.fit.fit(); } catch { /* 视图未完成布局时由 scheduleFit 补齐 */ }
      }
    }
    scheduleFit();
  }

  function press(key) {
    const binding = state.current;
    if (!binding || !current(binding)) return;
    const { xt } = binding.surface;
    if (key === 'ctrl' || key === 'alt') { state[key] = !state[key]; syncModifiers(); return; }
    if (key === 'smaller' || key === 'larger') {
      applyFontSize(state.fontSize + (key === 'larger' ? 1 : -1), true);
      return;
    }
    if (key === 'paste') { post('paste'); xt.focus(); return; }
    if (xt.modes.applicationCursorKeysMode && /^\x1b\[[ABCDHF]$/.test(key)) key = '\x1bO' + key[2];
    input(binding, modifiers(key));
    xt.focus();
  }

  function dumpBufferText(xt, maxLines) {
    const buffer = xt.buffer.active;
    state.tvCut = buffer.length > maxLines;
    const lines = [];
    for (let i = Math.max(0, buffer.length - maxLines); i < buffer.length; ++i) {
      const line = buffer.getLine(i);
      if (!line) continue;
      const nextWrapped = !!buffer.getLine(i + 1)?.isWrapped;
      const text = line.translateToString(!nextWrapped);
      if (line.isWrapped && lines.length) lines[lines.length - 1] += text;
      else lines.push(text);
    }
    while (lines.length && !lines[lines.length - 1]) lines.pop();
    return lines.join('\n');
  }

  function openTextView() {
    const binding = state.current;
    if (!binding) return;
    tvPre.textContent = dumpBufferText(binding.surface.xt, 3000);
    textview.hidden = false;
    tvPre.scrollTop = tvPre.scrollHeight;
  }

  const MAX_COPY_CHARS = 120000;
  const MAX_COPY_WIRE = 360000;
  function clipCopyText(raw, isSelection) {
    let out = raw;
    let charCut = false;
    if (out.length > MAX_COPY_CHARS) {
      out = isSelection ? out.slice(0, MAX_COPY_CHARS) : out.slice(-MAX_COPY_CHARS);
      charCut = true;
    }
    while (out.length > 0 && JSON.stringify(out).length > MAX_COPY_WIRE) {
      const nextLen = Math.max(1, Math.floor(out.length * 0.75));
      out = isSelection ? out.slice(0, nextLen) : out.slice(-nextLen);
      charCut = true;
    }
    return { text: out, charCut };
  }

  tvCopy.addEventListener('click', () => {
    const sel = String(getSelection() || '');
    const raw = sel || tvPre.textContent || '';
    if (!raw) return;
    const { text, charCut } = clipCopyText(raw, !!sel);
    if (text) post('copy', { text, selected: !!sel, cut: !sel && state.tvCut, charCut });
  });
  tvClose.addEventListener('click', () => { textview.hidden = true; });

  function applyTheme(message) {
    const root = document.documentElement.style;
    root.setProperty('--bg', message.bg || message.codeBg);
    root.setProperty('--code-bg', message.codeBg || message.bg);
    root.setProperty('--bg2', message.bg2 || message.bg);
    root.setProperty('--bg4', message.bg4 || message.bg2 || message.bg);
    root.setProperty('--border', message.border || 'rgba(128,128,128,.22)');
    root.setProperty('--foreground', message.fg);
    root.setProperty('--accent', message.accent);
    root.setProperty('--on-accent', message.onAccent || '#ffffff');
    root.setProperty('--muted', message.muted);
    root.setProperty('--radius', (message.radius ?? 9) + 'px');
    root.setProperty('--btn-radius', (message.btnRadius ?? 7) + 'px');
    root.colorScheme = message.dark ? 'dark' : 'light';
    state.text = message;
    state.theme = {
      background: message.codeBg || message.bg,
      foreground: message.fg,
      cursor: message.accent,
      cursorAccent: message.codeBg || message.bg,
      selectionBackground: message.selectionBg || (message.dark ? 'rgba(138,180,248,.35)' : 'rgba(26,115,232,.25)'),
    };
    if (!message.dark) Object.assign(state.theme, {
      black: '#24292f', red: '#cf222e', green: '#116329', yellow: '#7d4e00', blue: '#0550ae', magenta: '#8250df', cyan: '#1b7c83', white: '#6e7781',
      brightBlack: '#57606a', brightRed: '#a40e26', brightGreen: '#1a7f37', brightYellow: '#633c01',
      brightBlue: '#0969da', brightMagenta: '#a475f9', brightCyan: '#3192aa', brightWhite: '#8c959f',
    });
    for (const surface of state.surfaces.values()) surface.xt.options.theme = state.theme;
    tvHint.textContent = message.selectHint || '';
    tvCopy.textContent = message.copy || '';
    tvClose.textContent = message.close || '';
    const pasteBtn = controlButtons.get('paste');
    if (pasteBtn) pasteBtn.setAttribute('aria-label', message.paste || '');
    if (message.fontSize !== undefined) applyFontSize(message.fontSize, false);
  }

  function message(event) {
    const data = decode(event.data);
    if (!data) return;
    const binding = state.current?.generation === data.generation ? state.current : null;
    switch (data.type) {
      case 'theme': applyTheme(data); break;
      case 'fontSize': applyFontSize(data.size, false); break;
      case 'show': activate(data); break;
      case 'hidden': detach(); break;
      case 'drop': drop(data.id); break;
      case 'frame': if (binding) receiveFrame(binding, data); break;
      case 'waiting': if (binding) waiting(binding); break;
      case 'unavailable': if (binding) end(binding); break;
      case 'paste': if (binding?.writable) paste(binding, data.text); break;
      case 'openTextView': openTextView(); break;
    }
  }

  window.addEventListener('message', event => {
    if (state.port || event.data !== 'hachineo-tool' || event.ports.length !== 1) return;
    state.port = event.ports[0];
    state.port.onmessage = message;
    post(typeof globalThis.Terminal === 'function' && typeof globalThis.FitAddon?.FitAddon === 'function' ? 'ready' : 'loadFailed');
  });
  new ResizeObserver(scheduleFit).observe(screen);
  document.addEventListener('visibilitychange', () => {
    const binding = state.current;
    if (!binding) return;
    if (document.hidden) cancelInput(binding);
    else scheduleFit();
  });
  syncModifiers();
})();
