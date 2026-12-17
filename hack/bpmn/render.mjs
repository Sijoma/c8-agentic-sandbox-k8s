// Renders process.bpmn (next to render.html) to an SVG with bpmn-js, the viewer Camunda's tools use, in headless Chrome
// over the DevTools protocol. Usage: node render.mjs OUT_SVG  (CHROME: the Chrome or Chromium binary)
import { spawn } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const out = process.argv[2];
const port = 9300 + Math.floor(Math.random() * 600);
const chrome = spawn(process.env.CHROME, ['--headless=new', '--disable-gpu', '--allow-file-access-from-files',
  `--remote-debugging-port=${port}`, `--user-data-dir=${mkdtempSync(join(tmpdir(), 'render-bpmn.'))}`, 'about:blank'],
{ stdio: 'ignore' });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let targets;
for (let i = 0; i < 100 && !targets?.length; i++) {
  try { targets = await (await fetch(`http://127.0.0.1:${port}/json`)).json(); } catch { await sleep(100); }
}
const ws = new WebSocket(targets.find((t) => t.type === 'page').webSocketDebuggerUrl);
await new Promise((r) => ws.addEventListener('open', r));
let id = 0;
const pending = new Map();
ws.addEventListener('message', (e) => { const m = JSON.parse(e.data); pending.get(m.id)?.(m); pending.delete(m.id); });
const send = (method, params = {}) => new Promise((r) => { pending.set(++id, r); ws.send(JSON.stringify({ id, method, params })); });
await send('Page.navigate', { url: `file://${process.cwd()}/render.html` });
let svg;
for (let i = 0; i < 100 && !svg; i++) {
  await sleep(100);
  svg = (await send('Runtime.evaluate', { expression: 'window.result', returnByValue: true })).result?.result?.value;
}
chrome.kill();
if (!svg || svg.startsWith('ERROR')) { console.error(svg || 'no SVG'); process.exit(1); }
writeFileSync(out, svg);
process.exit(0);
