import { after, test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const root = fileURLToPath(new URL('../../', import.meta.url));
const sources = path.join(root, 'android/java');
let tmp;
after(async () => { if (tmp) await fs.rm(tmp, { recursive: true, force: true }); });
const javac = spawnSync('javac', ['-version'], { encoding: 'utf8' });
const unavailable = javac.error?.code === 'ENOENT';

const officeSource = await fs.readFile(new URL('../../android/assets/native-documents/document-office.js', import.meta.url), 'utf8');

function officePage(response) {
  const renderers = new Map();
  let workerStarts = 0, cancelled = 0;
  const stopAfterRead = new Error('bytes reached worker startup');
  const body = {
    cancel: async () => { cancelled++; },
    getReader: () => {
      const reader = new ReadableStream({ start: stream => {
        for (const chunk of response.chunks) stream.enqueue(Uint8Array.from(chunk));
        stream.close();
      }}).getReader();
      return { read: () => reader.read(), releaseLock: () => reader.releaseLock(), cancel: () => { cancelled++; return reader.cancel(); } };
    },
  };
  const headers = new Headers(response.headers);
  vm.runInNewContext(officeSource, {
    DocumentTool: { register: (kind, renderer) => renderers.set(kind, renderer) },
    fetch: async () => ({ status: response.status ?? 200, headers, body }),
    Worker: class { constructor() { workerStarts++; throw stopAfterRead; } },
  });
  return { run: kind => renderers.get(kind)({ signal: new AbortController().signal }, '/api/document'),
    stopAfterRead, workerStarts: () => workerStarts, cancelled: () => cancelled };
}

test('Office renderers use the bound size despite duplicate, missing or inaccurate Content-Length', async () => {
  for (const kind of ['docx', 'sheet']) {
    for (const lengths of [['4', '4'], ['1', '4'], ['0'], []]) {
      const page = officePage({ headers: [...lengths.map(value => ['Content-Length', value]), ['X-Document-Length', '4']],
        chunks: [[80], [75, 3, 4]] });
      await assert.rejects(page.run(kind), error => error === page.stopAfterRead);
      assert.equal(page.workerStarts(), 1);
      assert.equal(page.cancelled(), 1);
    }
  }
});

test('Office renderers reject missing, ambiguous, oversized, partial or incomplete bodies before starting a worker', async () => {
  const invalid = [
    [[], [[1, 2, 3, 4]]], [['0'], []], [['-1'], []], [['4, 4'], [[1, 2, 3, 4]]],
    [['4', '4'], [[1, 2, 3, 4]]], [[String(32 * 1024 * 1024 + 1)], []],
    [['4'], [[1, 2, 3]]], [['4'], [[1, 2, 3, 4], [5]]], [['4'], [[1, 2, 3, 4]], 206],
  ];
  for (const [lengths, chunks, status] of invalid) {
    const page = officePage({ headers: [['Content-Length', '4'], ...lengths.map(value => ['X-Document-Length', value])], chunks, status });
    await assert.rejects(page.run('docx'), { message: /^(Document unavailable|Unexpected file length|Incomplete document)$/ });
    assert.equal(page.workerStarts(), 0);
    assert.equal(page.cancelled(), 1);
  }
});

test('P3 native tools bind preview resources, gateway ports, Office cache and PDF actions', { skip: unavailable }, async () => {
  tmp = await fs.mkdtemp(path.join(process.env.TMPDIR || os.tmpdir(), 'p3-tools-'));
  const source = path.join(tmp, 'ToolCases.java');
  await fs.writeFile(source, `
import ha.chi.neo.ui.model.PdfToolRequest;
import ha.chi.neo.ui.model.ToolBrowserPolicy;
import ha.chi.neo.ui.model.ToolDocument;
import java.net.URI;
import java.util.List;
public final class ToolCases {
  private static void yes(boolean pass, String test) { if (!pass) throw new AssertionError(test); }
  private static void bad(Runnable f) { try { f.run(); } catch (IllegalArgumentException good) { return; } throw new AssertionError("accepted invalid input"); }
  public static void main(String[] ignored) {
    int gateway = 17930;
    for (String url : List.of("http://127.0.0.1:9893/api/status", "http://localhost:9895/", "https://example.test:17930/", "http://127.0.0.2:8720/", "https://id.tools.hachineo.invalid/", "file:///x", "https://somebody@example.test/"))
      yes(!ToolBrowserPolicy.allowed(ToolBrowserPolicy.webUrl(url), gateway), "destination gate " + url);
    yes(ToolBrowserPolicy.address("localhost:8080/page").toString().equals("http://localhost:8080/page"), "local address");
    yes(ToolBrowserPolicy.address("example.org") != null && ToolBrowserPolicy.address("some search terms") == null, "no silent search submission");
    String cap = "1234567890abcdef12345678";
    URI grant = ToolBrowserPolicy.previewGrant("http://localhost:23000/" + cap + "/page.html", gateway);
    yes(grant != null, "accept server grant");
    yes(ToolBrowserPolicy.previewGrant(grant + "?cc_devtools=1", gateway) == null, "grant cannot turn on server-side script injection");
    yes(ToolBrowserPolicy.previewGrant("http://localhost:23000/" + cap + "/%2e%2e%2fother", gateway) == null, "reject grant traversal");
    var office = ToolDocument.of("/workspace/报告 X.DOCX");
    yes(office.kind() == ToolDocument.Kind.DOCX && ToolDocument.of("/workspace/a.csv") == null, "Office dispatch preserves native CSV source");
    String converted = office.convertedRequest("/api/office/pdf?path=%2Fother%2Fsecret&k=01234567890123456789");
    yes(converted.contains("%E6%8A%A5%E5%91%8A%20X.DOCX") && !converted.contains("secret"), "convert cache key bound to original file");
    bad(() -> office.convertedRequest("https://localhost/api/office/pdf?k=01234567890123456789"));
    bad(() -> office.convertedRequest("/api/office/pdf?k=01234567890123456789&k=98765432109876543210"));
    var merge = new PdfToolRequest(PdfToolRequest.Operation.MERGE, List.of("/a.pdf", "/b.PDF"), "/out/new", "", 90, "screen", 72, "png").body();
    yes(merge.keySet().size() == 3 && merge.get("files").equals(List.of("/a.pdf", "/b.PDF")), "merge ordering and narrow body");
    bad(() -> new PdfToolRequest(PdfToolRequest.Operation.MERGE, List.of("/a.pdf", "/a.pdf"), "/out/new", "", 90, "screen", 72, "png").body());
    bad(() -> new PdfToolRequest(PdfToolRequest.Operation.EXTRACT, List.of("/a.pdf"), "/out/../bad", "8-2", 90, "screen", 72, "png").body());
    bad(() -> new PdfToolRequest(PdfToolRequest.Operation.EXTRACT, List.of("/a.pdf"), "/out/new", "8-2", 90, "screen", 72, "png").body());
    yes(PdfToolRequest.jobId(cap) && !PdfToolRequest.jobId("bad&id=" + cap), "job query uses only bounded server ID");
  }
}`);
  const result = spawnSync('javac', ['--release', '17', '-d', tmp, '-sourcepath', sources, source], { encoding: 'utf8', timeout: 30_000 });
  assert.equal(result.status, 0, result.stderr || result.error?.message);
  const ran = spawnSync('java', ['-cp', tmp, 'ToolCases'], { encoding: 'utf8', timeout: 15_000 });
  assert.equal(ran.status, 0, ran.stderr || ran.error?.message);
});

test('Wave 1 native Git & Archive pure-JVM contracts pass with explicit files[] and diff/archive bounds', { skip: unavailable }, async () => {
  const out = await fs.mkdtemp(path.join(process.env.TMPDIR || os.tmpdir(), 'wave1-git-arc-'));
  try {
    const testPath = path.join(root, 'android/tests/ha/chi/neo/ui/model/Wave1GitArchiveTest.java');
    const compiled = spawnSync('javac', ['--release', '17', '-d', out, '-sourcepath', sources, testPath], { encoding: 'utf8', timeout: 30_000 });
    assert.equal(compiled.status, 0, compiled.stderr || compiled.error?.message);
    const ran = spawnSync('java', ['-cp', out, 'ha.chi.neo.ui.model.Wave1GitArchiveTest'], { encoding: 'utf8', timeout: 15_000 });
    assert.equal(ran.status, 0, ran.stderr || ran.error?.message);
    assert.match(ran.stdout, /PASS Wave1GitArchiveTest/);
  } finally { await fs.rm(out, { recursive: true, force: true }); }
});
