(() => {
  'use strict';
  const MAX_FILE = 32 * 1024 * 1024;
  const MAX_DOC = 48 * 1024 * 1024;
  const WORD = new Set('p h1 h2 h3 h4 h5 h6 strong b em i u s del sup sub a img ul ol li table thead tbody tfoot tr td th caption br hr blockquote pre code span div'.split(' '));
  const GRID = new Set('colgroup col thead tbody tr th td'.split(' '));
  const DROP = new Set('script style iframe frame object embed form base svg math template noscript video audio'.split(' '));

  // Parse in an inert template. Do not migrate parsed nodes, custom elements, event attributes,
  // links to other documents, or remote resources into the tool's privileged document.
  function clean(html, sheet = false) {
    const template = document.createElement('template');
    template.innerHTML = sheet ? '<table>' + html + '</table>' : html;
    const source = sheet ? template.content.firstChild : template.content;
    const output = document.createDocumentFragment(), allowed = sheet ? GRID : WORD;
    let remaining = sheet ? 18000 : 50000;
    function visit(parent, into, depth) {
      if (depth > 96) throw new Error('Document nesting limit');
      for (const node of parent.childNodes) {
        if (--remaining < 0) throw new Error('Document node limit');
        if (node.nodeType === 3) { into.append(document.createTextNode(node.data)); continue; }
        if (node.nodeType !== 1 || DROP.has(node.localName) || node.namespaceURI !== 'http://www.w3.org/1999/xhtml') continue;
        const tag = node.localName;
        if (!allowed.has(tag)) { visit(node, into, depth + 1); continue; }
        const el = document.createElement(tag);
        if (!sheet) {
          const id = node.getAttribute('id') || (tag === 'a' && node.getAttribute('name'));
          if (id && id.length <= 256) el.id = 'word-' + id;
          if (tag === 'a') {
            const href = node.getAttribute('href');
            if (href?.startsWith('#') && href.length <= 257) el.setAttribute('href', href);
          }
          if (tag === 'img') {
            const src = node.getAttribute('src') || '';
            if (src.length > 24 * 1024 * 1024 || !/^data:image\/(png|jpe?g|gif|webp|bmp);base64,[a-z0-9+/]+={0,2}$/i.test(src)) continue;
            el.loading = 'lazy'; el.decoding = 'async';
            el.alt = (node.getAttribute('alt') || '').slice(0, 512);
            el.src = src;
          }
        } else if (tag === 'td') {
          const address = node.getAttribute('data-a') || '';
          if (/^[A-Z]{1,3}[1-9][0-9]{0,6}$/.test(address)) el.dataset.address = address;
        }
        if (tag === 'td' || tag === 'th') {
          for (const attr of ['colspan', 'rowspan']) {
            const value = node.getAttribute(attr) || '';
            if (/^[1-9][0-9]{0,3}$/.test(value)) el.setAttribute(attr, value);
          }
        }
        into.append(el); visit(node, el, depth + 1);
      }
    }
    if (source) visit(source, output, 0);
    return output;
  }

  async function readDocument(url, signal) {
    const response = await fetch(url, { signal, mode: 'same-origin', cache: 'no-store', credentials: 'omit', redirect: 'error' });
    const declared = response.headers.get('x-document-length') || '';
    // WebView can synthesize a second Content-Length or report only the currently buffered bytes.
    const length = /^[1-9][0-9]{0,7}$/.test(declared) ? Number(declared) : 0;
    if (response.status !== 200 || length < 1 || length > MAX_FILE || !response.body) {
      await response.body?.cancel();
      throw new Error('Document unavailable');
    }
    const output = new Uint8Array(length), reader = response.body.getReader();
    let used = 0;
    try {
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        if (used + value.length > output.length) throw new Error('Unexpected file length');
        output.set(value, used); used += value.length;
      }
      if (used !== length) throw new Error('Incomplete document');
      return output.buffer;
    } finally { await reader.cancel().catch(() => { /* Closed by abort or EOF. */ }); reader.releaseLock(); }
  }

  function openWorker(view, url) {
    const worker = new Worker(url);
    let stopped = false, pending = null, sequence = 0, timer = 0;
    function stop() {
      if (stopped) return;
      stopped = true;
      worker.terminate(); clearTimeout(timer);
      pending?.reject(new Error('Worker closed')); pending = null;
    }
    view.keep(stop);
    worker.onerror = event => { event.preventDefault(); stop(); };
    worker.onmessageerror = stop;
    worker.onmessage = ({ data }) => {
      if (!pending || data?.id !== sequence) return;
      const { resolve, reject } = pending; pending = null;
      clearTimeout(timer);
      if (data.error) reject(new Error('Document worker rejected input'));
      else resolve(data.value);
    };
    function ask(op, payload, transfer = []) {
      return new Promise((resolve, reject) => {
        if (pending || stopped || view.signal.aborted) { reject(new Error('Worker unavailable')); return; }
        pending = { resolve, reject };
        timer = setTimeout(stop, op === 'load' || op === 'convert' ? 110000 : 15000);
        try { worker.postMessage({ id: ++sequence, op, ...payload }, transfer); }
        catch (error) { stop(); }
      });
    }
    return { ask, stop };
  }

  DocumentTool.register('docx', async (view, url) => {
    const buffer = await readDocument(url, view.signal);
    if (view.signal.aborted) return;
    const worker = openWorker(view, '/office/docx-worker.js');
    const result = await worker.ask('convert', { buffer }, [buffer]);
    worker.stop();
    if (view.signal.aborted) return;
    if (typeof result?.html !== 'string' || result.html.length > MAX_DOC) throw new Error('Invalid Word layout');
    const article = document.createElement('article'), content = clean(result.html);
    if (content.hasChildNodes()) article.append(content);
    else article.textContent = view.text.empty;
    article.addEventListener('click', event => {
      const anchor = event.target.closest('a[href]');
      if (!anchor) return;
      event.preventDefault();
      let id = anchor.getAttribute('href').slice(1);
      try { id = decodeURIComponent(id); } catch { /* Preserve literal anchors with malformed escapes. */ }
      document.getElementById('word-' + id)?.scrollIntoView({ block: 'start' });
    });
    view.body.replaceChildren(article); view.shown();
  });

  DocumentTool.register('sheet', async (view, url) => {
    const buffer = await readDocument(url, view.signal);
    if (view.signal.aborted) return;
    const worker = openWorker(view, '/office/sheet-worker.js');
    const { names, active } = await worker.ask('load', { buffer }, [buffer]);
    if (view.signal.aborted) return;
    if (!Array.isArray(names) || names.length > 1000 || names.some(name => typeof name !== 'string')) throw new Error('Invalid worksheet list');
    if (!names.length) { view.body.textContent = view.text.empty; worker.stop(); view.shown(); return; }

    const sheets = document.createElement('select'), indicator = document.createElement('span');
    const note = document.createElement('div'), table = document.createElement('table');
    note.className = 'cell-summary'; note.setAttribute('aria-live', 'polite');
    sheets.title = view.text.worksheet; sheets.setAttribute('aria-label', view.text.worksheet);
    names.forEach((name, index) => sheets.append(new Option(name.slice(0, 256), String(index))));
    sheets.selectedIndex = Number.isInteger(active) && active >= 0 && active < names.length ? active : 0;
    let offsets = [null], page = 0, nextOffset, header = '', busy = false, done = false;
    const prev = view.button('‹', view.text.previous, () => move(page - 1));
    const next = view.button('›', view.text.next, () => move(page + 1));
    const controls = () => {
      sheets.disabled = busy; prev.disabled = busy || page <= 0;
      next.disabled = busy || done || !Number.isInteger(nextOffset);
    };
    const move = index => {
      if (index === offsets.length) offsets.push(nextOffset);
      void show(index).catch(view.fail);
    };
    async function show(index) {
      if (busy || index < 0 || index >= offsets.length || view.signal.aborted) return;
      busy = true; controls(); note.textContent = ''; page = index;
      const from = offsets[index];
      try {
        const result = await worker.ask('page', { sheet: sheets.selectedIndex, from });
        if (view.signal.aborted) return;
        if (result?.badRange) throw new Error('Invalid worksheet range');
        if (result?.empty) {
          table.replaceChildren(); note.textContent = view.text.empty; indicator.textContent = ''; done = true;
        } else {
          if (typeof result?.html !== 'string' || result.html.length > 256 * 1024 || typeof result.header !== 'string'
              || result.header.length > 32768 || !Number.isInteger(result.next) || result.next < 0
              || (from != null && result.next <= from && !result.done)) throw new Error('Invalid worksheet page');
          if (index === 0) header = result.header;
          table.replaceChildren(clean(header + '<tbody>' + result.html + '</tbody>', true));
          nextOffset = result.next; done = result.done === true;
          indicator.textContent = `${index + 1} · ${String(result.range || '').slice(0, 40)}`;
          if (result.cut) note.textContent = view.text.partial;
        }
        view.body.scrollTo(0, 0); view.shown();
      } finally { busy = false; if (!view.signal.aborted) controls(); }
    }
    sheets.onchange = () => { offsets = [null]; void show(0).catch(view.fail); };
    table.onclick = async event => {
      const address = event.target.closest('td')?.dataset.address;
      if (!address || busy || view.signal.aborted) return;
      busy = true; controls();
      try {
        const cell = await worker.ask('cell', { sheet: sheets.selectedIndex, addr: address });
        if (!view.signal.aborted) note.textContent = (address + '  ' + cell.text + (cell.formula ? '   =' + cell.formula : '')).slice(0, 8192);
      } catch (error) { view.fail(); }
      finally { busy = false; if (!view.signal.aborted) controls(); }
    };
    view.controls.append(sheets, prev, indicator, next); view.controls.hidden = false;
    view.body.replaceChildren(note, table); await show(0);
  });
})();
