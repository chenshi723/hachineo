(() => {
  'use strict';
  const PAGE_PIXELS = 8_000_000;
  let library;
  async function loadPdf() {
    await import('/pdfjs/compat.mjs');
    const pdf = await import('/pdfjs/pdf.min.mjs');
    pdf.GlobalWorkerOptions.workerSrc = '/pdfjs/pdf.worker.compat.mjs';
    return pdf;
  }

  DocumentTool.register('pdf', async (view, url) => {
    const pdf = await (library ||= loadPdf());
    if (view.signal.aborted) return;
    const task = pdf.getDocument({ url, cMapUrl: '/pdfjs/cmaps/', cMapPacked: true, wasmUrl: '/pdfjs/wasm/',
      isEvalSupported: false, maxImageSize: 16_000_000, disableFontFace: false });
    view.keep(() => task.destroy().catch(() => { /* The document may already be closed by WebView teardown. */ }));
    task.onPassword = submit => {
      if (view.signal.aborted) return;
      const form = document.createElement('form'), input = document.createElement('input');
      form.className = 'password';
      input.type = 'password'; input.autocomplete = 'off'; input.maxLength = 512;
      input.placeholder = view.text.password; input.setAttribute('aria-label', view.text.password);
      const go = view.button(view.text.open, view.text.open, () => form.requestSubmit());
      form.onsubmit = event => {
        event.preventDefault();
        const value = input.value; input.value = '';
        if (!view.signal.aborted) submit(value);
      };
      form.append(input, go); view.body.replaceChildren(form); view.shown();
    };
    const documentPdf = await task.promise;
    if (view.signal.aborted) return;
    const pages = Math.min(documentPdf.numPages, 3000), label = document.createElement('span');
    let index = 1, zoom = 1, request = 0, active = null, timer = 0, drawnWidth = 0;
    let loop = null;
    const canvas = document.createElement('canvas');
    view.body.replaceChildren(canvas);
    const prev = view.button('‹', view.text.previous, () => move(-1));
    const next = view.button('›', view.text.next, () => move(1));
    const smaller = view.button('−', '−', () => resizeZoom(-0.25));
    const larger = view.button('+', '+', () => resizeZoom(0.25));
    view.controls.append(prev, label, next, smaller, larger); view.controls.hidden = false;
    const observer = new ResizeObserver(() => {
      clearTimeout(timer);
      if (view.body.clientWidth !== drawnWidth) timer = setTimeout(requestPage, 150);
    });
    observer.observe(view.body);
    view.keep(() => { clearTimeout(timer); observer.disconnect(); active?.cancel(); canvas.width = canvas.height = 0; });
    function move(step) {
      index = Math.max(1, Math.min(pages, index + step));
      view.body.scrollTo(0, 0);
      requestPage();
    }
    function resizeZoom(step) { zoom = Math.min(4, Math.max(0.5, zoom + step)); requestPage(); }
    function requestPage() {
      request++;
      active?.cancel();
      if (!loop) loop = renderLatest().finally(() => { loop = null; });
    }
    async function renderLatest() {
      for (let handled = 0; handled !== request && !view.signal.aborted;) {
        handled = request;
        label.textContent = `${index} / ${documentPdf.numPages}`;
        prev.disabled = index <= 1; next.disabled = index >= pages;
        smaller.disabled = zoom <= .5; larger.disabled = zoom >= 4;
        let page;
        try {
          page = await documentPdf.getPage(index);
          if (handled !== request || view.signal.aborted) continue;
          const original = page.getViewport({ scale: 1 });
          const width = drawnWidth = view.body.clientWidth;
          const ratio = Math.min(10, Math.max(.1, original.height / original.width));
          const cssWidth = Math.min(4096, Math.max(1, (width - 18) * zoom));
          const dpr = Math.min(3, window.devicePixelRatio || 1);
          const scale = Math.min(cssWidth * dpr / original.width,
            Math.sqrt(PAGE_PIXELS / (original.width * original.height)), 4096 / Math.max(original.width, original.height));
          if (!(scale > 0 && Number.isFinite(scale))) throw new Error('Invalid page size');
          const viewport = page.getViewport({ scale });
          canvas.width = Math.max(1, Math.floor(viewport.width)); canvas.height = Math.max(1, Math.floor(viewport.height));
          canvas.style.width = cssWidth + 'px'; canvas.style.height = cssWidth * ratio + 'px';
          active = page.render({ canvas, canvasContext: canvas.getContext('2d'), viewport });
          await active.promise;
          if (handled === request) view.shown();
        } catch (error) {
          if (!view.signal.aborted && handled === request && error.name !== 'RenderingCancelledException') view.fail();
        } finally {
          active = null;
          if (!view.signal.aborted) page?.cleanup();
        }
      }
    }
    requestPage();
  });
})();
