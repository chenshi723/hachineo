#!/usr/bin/env node
// Optional renderer acceptance. Uses only synthetic localhost documents and APK assets; no running gateway.
import assert from 'node:assert/strict';
import { spawn, execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { accessSync, statSync, constants as fsConst } from 'node:fs';
import fs from 'node:fs/promises';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import vm from 'node:vm';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';

function resolveChromiumBin() {
  if (process.env.CHROMIUM_BIN) return process.env.CHROMIUM_BIN;
  const names = ['chromium-headless', 'google-chrome', 'google-chrome-stable', 'chromium', 'chromium-browser'];
  const dirs = (process.env.PATH || '').split(path.delimiter).filter(Boolean);
  for (const name of names) {
    for (const dir of dirs) {
      const full = path.join(dir, name);
      try { accessSync(full, fsConst.X_OK); if (statSync(full).isFile()) return full; } catch { /* probe next */ }
    }
  }
  return 'chromium-headless';
}
const root = fileURLToPath(new URL('..', import.meta.url));
const baseTmp = process.env.TMPDIR ? path.resolve(process.env.TMPDIR) : os.tmpdir();
const work = await fs.mkdtemp(path.join(baseTmp, 'nt-'));
const profile = path.join(work, 'p');
const CHROMIUM_SOCKET_SUFFIX_SAMPLE = '.org.chromium.Chromium.XXXXXX/SingletonSocket';
const chromiumTmpDir = Buffer.byteLength(path.join(work, CHROMIUM_SOCKET_SUFFIX_SAMPLE), 'utf8') < 108 ? work : baseTmp;
const assets = path.join(root, 'android/assets'), web = path.join(root, 'gateway/web');
let child, server, ws, port;
let browserError = '', stdout = '';
const check = (yes, message) => { assert.ok(yes, message); console.log('PASS ' + message); };
async function until(fn, note, ms = 17000) {
  const end = Date.now() + ms;
  while (Date.now() < end) { const result = await fn(); if (result) return result; await delay(80); }
  throw Error('Timed out: ' + note + '\n' + browserError.slice(-1800));
}
function makePdf() {
  const stream = '0 1 0 rg 0 0 220 120 re f\n';
  const list = ['<< /Type /Catalog /Pages 2 0 R >>', '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 220 120] /Contents 4 0 R >>',
    `<< /Length ${stream.length} >>\nstream\n${stream}endstream`];
  let text = '%PDF-1.7\n'; const offsets = [];
  list.forEach((obj, index) => { offsets.push(text.length); text += `${index + 1} 0 obj\n${obj}\nendobj\n`; });
  const start = text.length;
  return Buffer.from(text + 'xref\n0 5\n0000000000 65535 f \n' + offsets.map(x => `${String(x).padStart(10, '0')} 00000 n \n`).join('')
    + `trailer\n<< /Root 1 0 R /Size 5 >>\nstartxref\n${start}\n%%EOF\n`);
}
async function makeDocx() {
  const folder = path.join(work, 'docx'); await fs.mkdir(path.join(folder, '_rels'), { recursive: true });
  await fs.mkdir(path.join(folder, 'word/_rels'), { recursive: true });
  await fs.writeFile(path.join(folder, '[Content_Types].xml'), '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>');
  await fs.writeFile(path.join(folder, '_rels/.rels'), '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>');
  await fs.writeFile(path.join(folder, 'word/_rels/document.xml.rels'), '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rIdLink1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" Target="javascript:window.__docxXss=1" TargetMode="External"/></Relationships>');
  await fs.writeFile(path.join(folder, 'word/document.xml'), '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><w:body><w:p><w:r><w:t>P3 Word 文档 &lt;script&gt;window.__docxXss=2&lt;/script&gt;&lt;img src=x onerror=window.__docxXss=3&gt;</w:t></w:r></w:p><w:p><w:hyperlink r:id="rIdLink1"><w:r><w:t>BadLink</w:t></w:r></w:hyperlink></w:p></w:body></w:document>');
  execFileSync('zip', ['-q', '-r', path.join(work, 'word.docx'), '.'], { cwd: folder });
  return fs.readFile(path.join(work, 'word.docx'));
}
async function makeSheet() {
  const scope = vm.createContext({});
  vm.runInContext(await fs.readFile(path.join(web, 'office/xlsx.full.min.js'), 'utf8'), scope);
  const X = scope.XLSX, book = X.utils.book_new();
  const rows = Array.from({ length: 320 }, (_, i) => i === 0
    ? ['Sheet row 1 <img src=x onerror=window.__xlsxXss=1>', 1]
    : ['Sheet row ' + (i + 1), i + 1]);
  X.utils.book_append_sheet(book, X.utils.aoa_to_sheet(rows), 'Data');
  X.utils.book_append_sheet(book, X.utils.aoa_to_sheet([['Other tab']]), 'Second');
  return Buffer.from(new Uint8Array(X.write(book, { type: 'array', bookType: 'xlsx' })));
}
const seen = new Set();
const csp = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data: blob:; media-src 'self'; connect-src 'self'; frame-src 'none'; form-action 'none'; base-uri 'none'";
const pickPage = '<!doctype html><html><head><meta charset="utf-8"><title>Pick</title></head><body><main><h1 id="hero">Local HTML</h1><p class="note">Body</p></main><script src="/vendor/cc-pick.js"></script></body></html>';
let id = 0, pending = new Map(), lastDocument;
function call(method, params = {}) {
  return new Promise((resolve, reject) => {
    const token = ++id, timer = setTimeout(() => { pending.delete(token); reject(Error('CDP timeout ' + method)); }, 15000);
    pending.set(token, m => { clearTimeout(timer); m.error ? reject(Error(m.error.message)) : resolve(m.result); });
    ws.send(JSON.stringify({ id: token, method, params }));
  });
}
async function evaluate(expression) {
  const value = await call('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
  if (value.exceptionDetails) throw Error(value.exceptionDetails.exception?.description || value.exceptionDetails.text);
  return value.result.value;
}
const readExpression = (kind) => `(() => {
  window.messages = [];
  const pair = new MessageChannel(), endpoint = pair.port1;
  window.testPort = endpoint;
  endpoint.onmessage = ({data}) => {
    const msg = JSON.parse(data); messages.push(msg);
    if (msg.type === 'ready') {
      endpoint.postMessage(JSON.stringify({type:'theme', previous:'Previous',next:'Next', password:'PDF password', open:'Open', worksheet:'Worksheet', empty:'Empty', partial:'Partial'}));
      endpoint.postMessage(JSON.stringify({type:'open',${kind ? `kind:${JSON.stringify(kind)},url:'/api/document'` : ''}}));
    }
  };
  window.postMessage('hachineo-tool',location.origin,[pair.port2]);
  return true;
})()`;
async function navigate(url, kind, selector) {
  await call('Page.navigate', { url });
  await until(() => evaluate(`!!document.querySelector(${JSON.stringify(selector)}) && document.readyState === 'complete'`).catch(() => false), url);
  await evaluate(readExpression(kind));
  const result = await until(() => evaluate("messages.find(m=>m.type==='shown'||m.type==='failed')").catch(() => false), 'first render ' + url);
  assert.equal(result.type, 'shown');
}
try {
  const pdf = makePdf(), word = await makeDocx(), sheet = await makeSheet();
  server = http.createServer(async (req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const route = url.pathname;
    const reply = (mime, data) => {
      res.writeHead(200, { 'content-type': mime, 'content-length': Buffer.byteLength(data), 'cache-control': 'no-store',
        'content-security-policy': csp, 'x-dns-prefetch-control': 'off', 'x-content-type-options': 'nosniff' });
      res.end(data);
    };
    seen.add(route);
    try {
      if (route === '/api/document' && lastDocument !== pdf) {
        // Exercise the Android contract with an HTTP stream that has no usable Content-Length.
        res.writeHead(200, { 'content-type': 'application/octet-stream', 'x-document-length': lastDocument.length,
          'cache-control': 'no-store', 'x-content-type-options': 'nosniff' });
        res.write(lastDocument.subarray(0, 8));
        return res.end(lastDocument.subarray(8));
      }
      if (route === '/api/document') return reply('application/octet-stream', lastDocument);
      if (route === '/pick-test.html') return reply('text/html; charset=utf-8', pickPage);
      const file = route.startsWith('/document') ? path.join(assets, 'native-documents', route.slice(1))
        : route.startsWith('/terminal') ? path.join(assets, 'native-terminal', route.slice(1)) : path.join(web, route);
      const mime = { '.html': 'text/html', '.css': 'text/css', '.js': 'text/javascript', '.mjs': 'text/javascript', '.wasm': 'application/wasm' }[path.extname(file)] || 'application/octet-stream';
      const bytes = await fs.readFile(file);
      reply(mime + (mime.startsWith('text/') ? '; charset=utf-8' : ''), bytes);
    } catch { res.writeHead(404).end(); }
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  port = server.address().port;
  child = spawn(resolveChromiumBin(), [
    '--headless=new', '--no-sandbox', '--disable-gpu', '--no-zygote', '--disable-dev-shm-usage',
    '--remote-debugging-port=0', '--remote-debugging-address=127.0.0.1', '--user-data-dir=' + profile,
    '--no-first-run', '--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-proxy-server',
    '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1', '--window-size=1100,760', 'about:blank',
  ], { env: { ...process.env, HOME: work, TMPDIR: chromiumTmpDir }, detached: true, stdio: ['ignore', 'pipe', 'pipe'] });
  child.on('error', e => { browserError += e.message; });
  child.stderr.on('data', part => { browserError = (browserError + part).slice(-10000); });
  child.stdout.on('data', part => { stdout = (stdout + part).slice(-10000); });
  const debug = await until(async () => {
    if (child.exitCode !== null) throw Error('Chromium exited: ' + child.exitCode + '\n' + browserError + stdout);
    try { return Number((await fs.readFile(path.join(profile, 'DevToolsActivePort'), 'utf8')).split('\n')[0]); }
    catch { return 0; }
  }, 'Chromium start');
  const tabs = await (await fetch('http://127.0.0.1:' + debug + '/json/list')).json();
  ws = new WebSocket(tabs.find(x => x.type === 'page').webSocketDebuggerUrl);
  await once(ws, 'open');
  const external = [];
  ws.addEventListener('message', ({ data }) => {
    const msg = JSON.parse(data);
    if (msg.id) { const fn = pending.get(msg.id); pending.delete(msg.id); fn?.(msg); }
    if (msg.method === 'Fetch.requestPaused') {
      const { requestId, request } = msg.params;
      if (new URL(request.url).origin === 'http://127.0.0.1:' + port) void call('Fetch.continueRequest', { requestId }).catch(() => {});
      else { external.push(request.url); void call('Fetch.failRequest', { requestId, errorReason: 'BlockedByClient' }).catch(() => {}); }
    }
  });
  await call('Page.enable'); await call('Fetch.enable', { patterns: [{ urlPattern: '*' }] });
  const base = 'http://127.0.0.1:' + port;
  lastDocument = pdf; await navigate(base + '/document.html?pdf', 'pdf', '#document');
  check(await evaluate("typeof window.CCApp === 'undefined'"), 'document pane has no CCApp host bridge');
  check(await evaluate(`(async () => {
    const s = document.createElement('script'); s.textContent = 'window.__inlineBlocked = true'; document.head.appendChild(s);
    let fetchBlocked = false;
    try { await fetch('https://example.invalid/csp-probe'); } catch { fetchBlocked = true; }
    return window.__inlineBlocked === undefined && fetchBlocked;
  })()`), 'document pane CSP blocks inline script execution and cross-origin fetch');
  check(await evaluate(`(() => { const c=document.querySelector('canvas'); return c.width>0 && c.getContext('2d').getImageData(10,10,1,1).data[1] === 255; })()`), 'PDF.js renders actual PDF pixels');
  check(seen.has('/pdfjs/pdf.worker.min.mjs'), 'PDF parser uses the same-origin PDF worker');
  // Reject bad URL / unknown kind / second MessageChannel port hijack in document.js
  await evaluate(`(() => {
    window.hijackMsgs = [];
    const hij = new MessageChannel();
    hij.port1.onmessage = ({data}) => window.hijackMsgs.push(JSON.parse(data));
    window.postMessage('hachineo-tool', location.origin, [hij.port2]);
    hij.port1.postMessage(JSON.stringify({type:'open', kind:'pdf', url:'/api/document'}));
    window.testPort.postMessage(JSON.stringify({type:'open', kind:'pdf', url:'https://evil.invalid/x.pdf'}));
    window.testPort.postMessage(JSON.stringify({type:'open', kind:'pdf', url:'/api/other'}));
    window.testPort.postMessage(JSON.stringify({type:'open', kind:'unknown', url:'/api/document'}));
    return true;
  })()`);
  await until(() => evaluate("window.messages.filter(m=>m.type==='failed').length >= 3"), 'document bad-url/kind rejections');
  check(await evaluate("window.messages.filter(m=>m.type==='failed').length === 3 && window.hijackMsgs.length === 0"),
    'document.js rejects non-/api/document URLs, unknown kinds, and secondary port hijacks');
  lastDocument = word; await navigate(base + '/document.html?docx', 'docx', '#document');
  check(await evaluate(`(() => {
    const art = document.querySelector('article');
    if (!art || !art.textContent.includes('P3 Word 文档')) return false;
    const badHref = [...art.querySelectorAll('a[href]')].some(a => /^\\s*javascript:/i.test(a.getAttribute('href') || ''));
    return window.__docxXss === undefined && !art.querySelector('script,img[onerror]') && !badHref;
  })()`), 'Mammoth worker renders real DOCX and neutralizes script/onerror/javascript: XSS');
  lastDocument = sheet; await navigate(base + '/document.html?sheet', 'sheet', '#document');
  check(await evaluate("document.querySelector('tbody').textContent.includes('Sheet row 1') && window.__xlsxXss === undefined && !document.querySelector('tbody img, tbody script')"),
    'SheetJS worker renders workbook rows safely without executing embedded HTML');
  await evaluate("document.querySelector('[aria-label=Next]').click()");
  await until(() => evaluate("document.querySelector('tbody tr th')?.textContent !== '1'"), 'sheet paging');
  check(await evaluate("document.querySelector('tbody tr th').textContent !== '1'"), 'worksheet pagination replaces the preceding page');
  await evaluate("document.querySelector('select').selectedIndex=1; document.querySelector('select').dispatchEvent(new Event('change')); true");
  await until(() => evaluate("document.querySelector('tbody')?.textContent.includes('Other tab')"), 'sheet selection');
  check(true, 'worksheet selection still works after paging');
  await call('Page.navigate', { url: base + '/pick-test.html' });
  await until(() => evaluate("window.__ccPick === 1 && !!document.querySelector('#hero') && document.readyState === 'complete'").catch(() => false), 'cc-pick.js boot');
  await evaluate(`(() => {
    window.__ccPickOff = 0;
    window.addEventListener('message', (e) => { if (e.source === window && e.data && e.data.cc === 'pickoff') window.__ccPickOff = 1; });
    window.__ccPicked = null;
    window.postMessage({ cc: 'pick' }, '*');
    return true;
  })()`);
  await until(() => evaluate("document.documentElement.style.cursor === 'crosshair'"), 'cc-pick active cursor');
  const point = await evaluate("(() => { const r=document.querySelector('#hero').getBoundingClientRect(); return {x:r.left+12,y:r.top+12}; })()");
  await call('Input.dispatchMouseEvent', { type: 'mousePressed', button: 'left', clickCount: 1, ...point });
  await call('Input.dispatchMouseEvent', { type: 'mouseReleased', button: 'left', clickCount: 1, ...point });
  const picked = await until(() => evaluate("window.__ccPicked"), 'cc-pick element pick');
  check(picked && picked.sel === '#hero' && picked.tag === 'h1' && picked.text === 'Local HTML'
    && typeof picked.html === 'string' && picked.html.includes('Local HTML')
    && await evaluate("document.documentElement.style.cursor === ''"),
    'cc-pick.js selects clicked element with bounded selector, text, and HTML');
  await evaluate("window.__ccPicked = null; window.__ccPickOff = 0; window.postMessage({ cc: 'pick' }, '*'); true");
  await until(() => evaluate("document.documentElement.style.cursor === 'crosshair'"), 'cc-pick re-armed');
  await evaluate("document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); true");
  await until(() => evaluate("window.__ccPickOff === 1 && document.documentElement.style.cursor === ''"), 'cc-pick Escape cancel');
  await call('Input.dispatchMouseEvent', { type: 'mousePressed', button: 'left', clickCount: 1, ...point });
  await call('Input.dispatchMouseEvent', { type: 'mouseReleased', button: 'left', clickCount: 1, ...point });
  check(await evaluate("window.__ccPicked === null && window.__ccPickOff === 1"),
    'cc-pick.js Escape exits pick mode and notifies host via pickoff message');
  // #36: Terminal text view copy keeps 12,001 chars intact and flags charCut when exceeding 120,000 chars
  await call('Page.navigate', { url: base + '/terminal.html' });
  await until(() => evaluate("!!document.getElementById('tv-copy') && document.readyState === 'complete'").catch(() => false), 'terminal boot');
  await evaluate(`(() => {
    window.termMsgs = [];
    const pair = new MessageChannel(), ep = pair.port1;
    window.termPort = ep;
    ep.onmessage = ({data}) => {
      const m = JSON.parse(data); window.termMsgs.push(m);
      if (m.type === 'ready') ep.postMessage(JSON.stringify({type:'show', id:'t1', generation:1, alive:true, writable:true}));
    };
    window.postMessage('hachineo-tool', location.origin, [pair.port2]);
    return true;
  })()`);
  await until(() => evaluate("window.termMsgs.some(m=>m.type==='ready')"), 'terminal ready');
  check(await evaluate("typeof window.CCApp === 'undefined'"), 'terminal pane has no CCApp host bridge');
  // Real xterm replay -> textview output -> sanitized paste -> readonly lock
  await evaluate(`(() => {
    const ep = window.termPort;
    ep.postMessage(JSON.stringify({type:'frame', generation:1, serial:1, event:'replay', json:JSON.stringify({data:'hello-xterm\\r\\n', total:13}), more:false}));
    return true;
  })()`);
  await until(() => evaluate("window.termMsgs.some(m=>m.type==='frameAck' && m.serial===1 && m.accepted===true)"), 'terminal replay ack');
  await evaluate(`(() => { window.termPort.postMessage(JSON.stringify({type:'openTextView', generation:1})); return true; })()`);
  check(await until(() => evaluate("document.getElementById('tv-pre').textContent.includes('hello-xterm')"), 'terminal replay rendered in buffer'),
    'terminal xterm renders replayed output into active buffer');
  await evaluate(`(() => {
    document.getElementById('textview').hidden = true;
    window.termPort.postMessage(JSON.stringify({type:'paste', generation:1, text:'ls\\x1b[201~evil'}));
    return true;
  })()`);
  const pasteIn = await until(() => evaluate("window.termMsgs.find(m=>m.type==='input')"), 'terminal paste input');
  check(pasteIn && pasteIn.text === 'lsevil', 'terminal paste strips bracketed-paste terminator and forwards clean input');
  await evaluate(`(() => {
    window.termPort.postMessage(JSON.stringify({type:'show', id:'t2', generation:2, alive:true, writable:false}));
    window.termPort.postMessage(JSON.stringify({type:'frame', generation:2, serial:1, event:'replay', json:JSON.stringify({data:'ro\\r\\n', total:4}), more:false}));
    return true;
  })()`);
  await until(() => evaluate("window.termMsgs.some(m=>m.type==='frameAck' && m.generation===2 && m.accepted===true)"), 'terminal readonly replay ack');
  await evaluate(`(() => {
    window.termPort.postMessage(JSON.stringify({type:'paste', generation:2, text:'should-not-send'}));
    return true;
  })()`);
  await delay(60);
  check(await evaluate("window.termMsgs.filter(m=>m.type==='input' && m.generation===2).length === 0"),
    'terminal readonly session drops paste/input forwarding');
  await evaluate(`(() => {
    window.termPort.postMessage(JSON.stringify({type:'show', id:'t1', generation:3, alive:true, writable:true}));
    return true;
  })()`);
  await until(() => evaluate("window.termMsgs.some(m=>m.type==='subscribe' && m.generation===3)"), 'terminal t1 reactivated');
  await evaluate(`(() => {
    const pre = document.getElementById('tv-pre'), tv = document.getElementById('textview');
    tv.hidden = false;
    pre.textContent = 'HEAD_' + 'x'.repeat(11991) + '_TAIL';
    getSelection().removeAllRanges();
    document.getElementById('tv-copy').click();
    return true;
  })()`);
  const copy12k = await until(() => evaluate("window.termMsgs.filter(m=>m.type==='copy')[0]"), 'terminal 12k copy');
  check(copy12k && copy12k.text.length === 12001 && copy12k.text.startsWith('HEAD_') && copy12k.text.endsWith('_TAIL') && !copy12k.charCut,
    'terminal text view copies 12,001 chars intact without dropping prefix');
  await evaluate(`(() => {
    const pre = document.getElementById('tv-pre');
    pre.textContent = 'HEAD_' + 'y'.repeat(124990) + '_TAIL';
    getSelection().removeAllRanges();
    document.getElementById('tv-copy').click();
    return true;
  })()`);
  const copy125k = await until(() => evaluate("window.termMsgs.filter(m=>m.type==='copy')[1]"), 'terminal 125k copy');
  check(copy125k && copy125k.text.length === 120000 && copy125k.text.endsWith('_TAIL') && copy125k.charCut === true,
    'terminal full copy over 120k chars marks charCut=true');
  await evaluate(`(() => {
    const pre = document.getElementById('tv-pre');
    const r = document.createRange(); r.selectNodeContents(pre);
    const s = getSelection(); s.removeAllRanges(); s.addRange(r);
    document.getElementById('tv-copy').click();
    s.removeAllRanges();
    return true;
  })()`);
  const copySel125k = await until(() => evaluate("window.termMsgs.filter(m=>m.type==='copy')[2]"), 'terminal 125k selection copy');
  check(copySel125k && copySel125k.selected === true && copySel125k.text.length === 120000 && copySel125k.text.startsWith('HEAD_') && copySel125k.charCut === true,
    'terminal long selection copy over 120k chars preserves start and marks charCut=true');
  check(!seen.has('/unexpected') && external.length === 0 && await evaluate("document.cookie === ''"), 'renderers make no external requests or cookie writes');
} finally {
  ws?.close();
  if (child?.pid) { try { process.kill(-child.pid, 'SIGKILL'); } catch { /* Already stopped. */ } }
  if (server) { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); }
  if (chromiumTmpDir !== work) {
    try {
      const sockTarget = await fs.readlink(path.join(profile, 'SingletonSocket'));
      const sockDir = path.dirname(sockTarget);
      const [realSockParent, realTmp] = await Promise.all([
        fs.realpath(path.dirname(sockDir)),
        fs.realpath(chromiumTmpDir),
      ]);
      if (realSockParent === realTmp && /^\.?org\.chromium\.Chromium\./.test(path.basename(sockDir))) {
        await fs.rm(sockDir, { recursive: true, force: true });
      }
    } catch { /* Socket link absent or already cleaned. */ }
  }
  await fs.rm(work, { recursive: true, force: true });
}
