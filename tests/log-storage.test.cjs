'use strict';
// Settings → "Keep logs in memory only" (issue #146) in dashboard.html. Loading and saving the
// checkbox is covered in ipcam-dashboard.test.cjs, the API in dashboard-mock.test.cjs, and the
// phone side (buffered log files, Caddy and sshd changes) in LogStoreCoreTest.kt and friends.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {strictNodes, staticIds} = require('./standin-dom.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
const STATIC = staticIds(html);
const script = html.split('<script>')[1].split('</script>')[0];
const section = script.slice(script.indexOf('// ---- Log storage ---'), script.indexOf('// ---- IPCam and settings ---'));

function load(language) {
  // Strict stand-in DOM: the section may only touch elements the real markup contains.
  const dom = strictNodes(STATIC);
  const ctx = vm.createContext({$: dom.$, moduleConnectionLocale: () => language});
  vm.runInContext(section, ctx);
  return {ctx, els: dom.nodes};
}

test('the Settings form has the memory-only logs checkbox, off unless the phone says otherwise', () => {
  const form = html.slice(html.indexOf('<form class="card pad ipcam-stack" id="settingsForm">'), html.indexOf('</form>', html.indexOf('id="settingsForm"')));
  assert.match(form, /<input id="settingsMemoryLogs" type="checkbox"/);
  assert.match(form, /<span id="memoryLogsLabel">Keep logs in memory only<\/span>/);
  assert.doesNotMatch(form, /memoryLogsHelp/); // no description under the setting
  assert.doesNotMatch(form, /id="settingsMemoryLogs"[^>]*checked/);
  assert.ok(section.length > 0, 'the section marker exists');
});

test('the copy exists in English, Portuguese, Arabic and Russian with the same keys', () => {
  const copy = vm.runInContext('logStorageCopy', load('en').ctx);
  assert.deepEqual(Object.keys(copy).sort(), ['ar', 'en', 'pt-BR', 'ru']);
  const keys = Object.keys(copy.en).sort();
  for (const locale of ['pt-BR', 'ar', 'ru']) {
    assert.deepEqual(Object.keys(copy[locale]).sort(), keys, locale);
    for (const k of keys) assert.ok(copy[locale][k] && copy[locale][k] !== copy.en[k], `${locale}.${k}`);
  }
  // The static HTML is the English copy, so a page that fails to run scripts still reads right.
  assert.ok(html.includes(`<span id="memoryLogsLabel">${copy.en.label}</span>`));
});

test('the label and hint follow the browser language, right to left for Arabic', () => {
  const pt = load('pt-BR');
  assert.equal(pt.els['#memoryLogsLabel'].textContent, 'Manter logs só na memória');
  assert.equal(pt.els['#memoryLogsLabel'].lang, 'pt-BR');
  assert.equal(pt.els['#memoryLogsLabel'].dir, 'ltr');
  const ar = load('ar');
  assert.equal(ar.els['#memoryLogsLabel'].dir, 'rtl');
  assert.equal(ar.els['#memoryLogsLabel'].lang, 'ar');
  const ru = load('ru');
  assert.equal(ru.els['#memoryLogsLabel'].textContent, 'Хранить журналы только в памяти');
  assert.equal(ru.els['#memoryLogsLabel'].lang, 'ru');
  assert.equal(ru.els['#memoryLogsLabel'].dir, 'ltr');
  const other = load('fr');
  assert.equal(other.els['#memoryLogsLabel'].textContent, 'Keep logs in memory only');
  assert.equal(other.els['#memoryLogsLabel'].lang, 'en');
});
