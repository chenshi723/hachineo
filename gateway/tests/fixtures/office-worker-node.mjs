// Node bridge for the unchanged browser worker protocol (sheet-worker.js / docx-worker.js); no app/gateway/config imports.
import { parentPort, workerData } from "node:worker_threads";
import fs from "node:fs";
import vm from "node:vm";
import path from "node:path";
globalThis.self = globalThis;
globalThis.importScripts = (...urls) => {
  for (const url of urls) {
    const file = path.join(workerData.web, url.replace(/^\//, ""));
    vm.runInThisContext(fs.readFileSync(file, "utf8"), { filename: file });
  }
};
globalThis.postMessage = data => parentPort.postMessage(data);
const scriptRel = workerData.script || "office/sheet-worker.js";
vm.runInThisContext(fs.readFileSync(path.join(workerData.web, scriptRel), "utf8"), { filename: path.basename(scriptRel) });
parentPort.on("message", data => self.onmessage({ data }));
