(() => {
  'use strict';
  const controls = document.getElementById('controls'), body = document.getElementById('document');
  let port = null, current = null;
  const renderers = new Map(), text = {};
  const send = (type) => port?.postMessage(JSON.stringify({ type }));
  const button = (label, title, action) => {
    const node = document.createElement('button');
    node.type = 'button'; node.textContent = label; node.setAttribute('aria-label', title);
    node.onclick = action;
    return node;
  };
  function close() {
    const old = current;
    current = null;
    old?.stop();
    controls.replaceChildren(); controls.hidden = true;
    body.replaceChildren(); body.className = '';
  }
  async function open(kind, url) {
    close();
    const render = renderers.get(kind);
    if (!render || url !== '/api/document') { send('failed'); return; }
    const stopper = new AbortController(), cleanup = [];
    const work = { body, controls, text, button, signal: stopper.signal,
      keep: fn => cleanup.push(fn),
      shown: () => { if (current === work) send('shown'); },
      fail: () => { if (current === work) { close(); send('failed'); } },
      stop: () => { stopper.abort(); for (const fn of cleanup) fn(); } };
    current = work;
    try { await render(work, url); }
    catch (error) { work.fail(); }
  }
  function receive(event) {
    let data;
    try { data = JSON.parse(event.data); }
    catch { return; }
    if (data.type === 'open') void open(data.kind, data.url);
    else if (data.type === 'theme') {
      for (const prop of ['bg', 'fg', 'line', 'surface']) {
        if (/^#[0-9a-f]{6}$/.test(data[prop])) document.documentElement.style.setProperty('--' + prop, data[prop]);
      }
      document.documentElement.lang = data.lang || 'zh';
      Object.assign(text, data);
    }
  }
  window.DocumentTool = { register: (kind, render) => renderers.set(kind, render) };
  window.addEventListener('message', event => {
    if (port || event.data !== 'hachineo-tool' || event.ports.length !== 1) return;
    port = event.ports[0]; port.onmessage = receive; send('ready');
  });
  window.addEventListener('pagehide', close);
})();
