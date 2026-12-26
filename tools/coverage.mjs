#!/usr/bin/env node
// Measures what the site's own scripts execute in a real browser.
//
//     node tools/coverage.mjs
//
// Serves the repository root over http (web/app.js imports ../sdk/sambung.js,
// which file:// refuses for modules), loads web/index.html in headless Chrome,
// builds a brief, pastes a reply that passes the check and one that fails it,
// then prints the ranges V8 executed in the page's own scripts. Exits non-zero
// when a check fails, so a run that breaks the page is red.
//
// Needs Node 22 or newer (the CDP client is the global WebSocket) and a
// Chrome/Chromium binary (CHROME_PATH overrides the search).

import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { dirname, extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const { collect } = require('./v8-coverage.cjs');

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.png': 'image/png',
};

const server = createServer(async (request, response) => {
  const path = normalize(decodeURIComponent(new URL(request.url, 'http://x').pathname));
  const file = join(ROOT, path === '/' ? 'web/index.html' : path);
  try {
    const body = await readFile(file);
    response.writeHead(200, { 'content-type': TYPES[extname(file)] || 'application/octet-stream' });
    response.end(body);
  } catch {
    response.writeHead(404);
    response.end('not found');
  }
});
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const base = `http://127.0.0.1:${server.address().port}/web/index.html`;

const checks = [];
function check(name, ok, detail) {
  checks.push({ name, ok, detail });
}

async function evaluate(cdp, sessionId, expression) {
  const result = await cdp.send(
    'Runtime.evaluate',
    { expression, returnByValue: true, awaitPromise: true },
    sessionId
  );
  if (result.exceptionDetails) {
    throw new Error(result.exceptionDetails.exception?.description || result.exceptionDetails.text);
  }
  return result.result.value;
}

let result;
try {
  result = await collect({
    url: base,
    settleMs: 300,
    setup: async ({ cdp, sessionId, sleep }) => {
      const templates = await evaluate(
        cdp,
        sessionId,
        'JSON.stringify([document.querySelectorAll("#template option").length, document.getElementById("template").value])'
      );
      check('the template picker is filled and starts on the item list', templates === '[4,"items"]', templates);

      await evaluate(
        cdp,
        sessionId,
        '(function () { var t = document.getElementById("task"); t.value = "suggest three names for a playlist about rain"; t.dispatchEvent(new Event("input", {bubbles: true})); })()'
      );
      const brief = await evaluate(cdp, sessionId, 'document.getElementById("brief").value');
      check(
        'the brief carries the request',
        brief.includes('suggest three names for a playlist about rain'),
        brief.slice(0, 80)
      );

      await evaluate(
        cdp,
        sessionId,
        '(function () { var r = document.getElementById("reply"); r.value = JSON.stringify({items: ["monsoon", "drizzle", "petrichor"]}); })()'
      );
      await evaluate(cdp, sessionId, 'document.getElementById("checkReply").click()');
      const passed = await evaluate(
        cdp,
        sessionId,
        'JSON.stringify([document.getElementById("status").className, document.getElementById("status").textContent.slice(0, 40), document.getElementById("resultBlock").classList.contains("hidden"), document.getElementById("result").value.includes("petrichor"), JSON.parse(localStorage.getItem("sambung.history.v1") || "[]").length])'
      );
      const [kind, text, hidden, stored, history] = JSON.parse(passed);
      check('a reply in the expected shape passes', kind === 'ok' && text.startsWith('reply passed the check'), `${kind} / ${text}`);
      check('the checked reply is shown', hidden === false && stored === true, `${hidden} / ${stored}`);
      check('the pass is written to the local history', history === 1, String(history));

      await evaluate(
        cdp,
        sessionId,
        '(function () { var r = document.getElementById("reply"); r.value = "{\\"items\\": \\"not a list\\"}"; })()'
      );
      await evaluate(cdp, sessionId, 'document.getElementById("checkReply").click()');
      const failed = await evaluate(
        cdp,
        sessionId,
        'JSON.stringify([document.getElementById("status").className, document.getElementById("status").textContent.slice(0, 30), document.getElementById("resultBlock").classList.contains("hidden"), JSON.parse(localStorage.getItem("sambung.history.v1") || "[]").length])'
      );
      const [fkind, ftext, fhidden, fhistory] = JSON.parse(failed);
      check('a reply in the wrong shape is refused', fkind === 'err' && ftext.startsWith('reply did not pass the check'), `${fkind} / ${ftext}`);
      check('a refused reply is not shown as a result', fhidden === true, String(fhidden));
      check('a refused reply does not enter the history', fhistory === 1, String(fhistory));
    },
  });
} finally {
  server.close();
}

for (const { name, ok, detail } of checks) {
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${ok ? '' : ' :: got ' + detail}`);
}

const totals = new Map();
for (const entry of result.scripts) {
  if (!entry.url) continue;
  let covered = 0;
  let total = 0;
  for (const fn of entry.functions) {
    for (const range of fn.ranges) {
      total += 1;
      if (range.count > 0) covered += 1;
    }
  }
  const previous = totals.get(entry.url) || { covered: 0, total: 0 };
  totals.set(entry.url, { covered: previous.covered + covered, total: previous.total + total });
}
const files = [...totals.entries()]
  .map(([url, counts]) => ({ url, ...counts }))
  .sort((a, b) => a.url.localeCompare(b.url));
const covered = files.reduce((n, f) => n + f.covered, 0);
const total = files.reduce((n, f) => n + f.total, 0);
console.log(`browser coverage (sambung): ${files.length} scripts, ranges ${covered}/${total}`);
for (const f of files) console.log(`  ${new URL(f.url).pathname} ${f.covered}/${f.total}`);
for (const error of result.consoleErrors) console.error(`page error: ${error}`);

process.exit(checks.every((c) => c.ok) ? 0 : 1);
