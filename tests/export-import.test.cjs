'use strict';
// Import & Export page: its pure helpers and copy in all four dashboard languages, the page drawn and driven in
// node:vm, and the mock endpoints it uses. The phone's side (metadata, names, destination rules) is covered by
// ExportImportCoreTest.kt and the tar format by TarCoreTest.kt.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const zlib = require('node:zlib');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const slice = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
const copySection = slice('// ---- Dashboard copy', '// ---- End dashboard copy');
const helpers = slice('// ---- Export & Import helpers', '// ---- End export-import helpers');
const pageCode = slice('// ---- Export & Import ---', '// ---- End export-import ---');
const plain = x => JSON.parse(JSON.stringify(x));
const esc = s => String(s ?? '').replace(/[&<>"']/g, ch => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[ch]));

/** The copy catalogue and the helpers in one context, for a browser language. */
function load(language) {
  const body = {nodeType: 1, matches: () => false, closest: () => null, getAttribute: () => null, childNodes: [], firstElementChild: null};
  class MutationObserver { observe() {} takeRecords() { return []; } }
  const ctx = vm.createContext({navigator: {language}, localStorage: {getItem: () => null}, MutationObserver, Intl, Date, esc,
    document: {documentElement: {lang: 'en', dir: 'ltr'}, body, title: 'Homedroid'}});
  vm.runInContext(`${copySection}\n${helpers}\nthis.api = {DASH, t, eiSplit, eiDest, eiAgo, eiWhen, eiChecklistHtml, eiReadMeta};`, ctx);
  return ctx.api;
}
const EN = load('en');
const LOCALES = [['en-US', 'en'], ['pt-BR', 'pt-BR'], ['ar-SA', 'ar'], ['ru-RU', 'ru']];

test('markers are present and the page is wired into the dashboard', () => {
  assert.ok(helpers.length > 200 && pageCode.length > 1000);
  assert.ok(html.indexOf('// ---- End export-import helpers') < html.indexOf('// ---- Export & Import ---'));
  assert.ok(html.indexOf('// ---- End export-import ---') < html.indexOf('// ---- Root helpers'), 'outside the root slices');
  assert.match(html, /<a title="Import & Export" href="#export-import" data-tab="export-import">/);
  assert.match(html, /<section data-view="export-import" class="hidden">/);
  for (const id of ['eiHead', 'eiJob', 'eiExport', 'eiImport', 'eiHow']) assert.ok(html.includes(`id="${id}"`), id);
  for (const act of ['eiExport', 'eiDownload', 'eiPick', 'eiShowFiles', 'eiImportFile']) { assert.ok(pageCode.includes(`data-act="${act}"`) || html.includes(`data-act="${act}"`), act); assert.match(pageCode, new RegExp(`\\b${act}\\b`), act); }
  assert.ok(html.includes("registerPage('export-import', renderExportImport, 4000);"));
  assert.ok(html.includes('<symbol id="i-archive"'));
  assert.ok(html.includes("'#jobBox, #eiJob'"), 'the job log can be folded here');
  assert.ok(!html.includes('data-view="backups"') && !html.includes('#backups"'), 'the old backups page is gone');
});

test('the destination splits into a drive and a folder, and is put back together', () => {
  const vols = [{path: '/storage/emulated/0'}, {path: '/storage/7A1B-22F0'}, {path: '/storage/7A1B-22F0/Homedroid/x'}];
  assert.deepEqual(plain(EN.eiSplit('/storage/7A1B-22F0', vols)), {volume: '/storage/7A1B-22F0', folder: ''});
  assert.deepEqual(plain(EN.eiSplit('/storage/7A1B-22F0/exports/nas', vols)), {volume: '/storage/7A1B-22F0', folder: 'exports/nas'});
  assert.deepEqual(plain(EN.eiSplit('/storage/7A1B-22F0/Homedroid/x/y', vols)), {volume: '/storage/7A1B-22F0/Homedroid/x', folder: 'y'}, 'the longest drive wins');
  assert.deepEqual(plain(EN.eiSplit('/storage/7A1B-22F0-other', vols)), {volume: '/storage/7A1B-22F0-other', folder: '', unknown: true}, 'a lookalike name is not that drive');
  assert.deepEqual(plain(EN.eiSplit('', vols)), {volume: '', folder: '', unknown: false});
  assert.equal(EN.eiDest('/storage/7A1B-22F0/', ' /exports/nas/ '), '/storage/7A1B-22F0/exports/nas');
  assert.equal(EN.eiDest('/storage/7A1B-22F0', ''), '/storage/7A1B-22F0');
  assert.equal(EN.eiDest('', 'exports'), '');
});

test('every phrase the page can show has a row in all four languages', () => {
  const found = new Set(), add = s => found.add(s.replace(/\s+/g, ' ').trim());
  for (const m of pageCode.matchAll(/(?:toast|notice|ask)\(\s*(?:'(?:info|bad|warn)',\s*)?'((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  for (const m of pageCode.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  for (const m of helpers.matchAll(/return '((?:[^'\\]|\\.)*)';/g)) add(m[1].replace(/\\'/g, "'"));
  for (const m of helpers.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  for (const m of pageCode.matchAll(/>([A-Z][^<>${}]{2,200})</g)) add(m[1].replace(/&amp;/g, '&'));
  for (const k of ['Import & Export', 'Export', 'Module', 'Include the library', 'Drive', 'Import', 'Choose file', 'Show exports',
    'Type the module’s name to confirm', 'Import started', 'Export started', 'Upload a .tar.gz file from this computer']) add(k);
  assert.ok(found.size > 25, `found ${found.size} phrases`);
  for (const junk of ['bad', 'info', 'warn', '']) found.delete(junk);
  const missing = [...found].filter(s => !EN.DASH.has(s));
  assert.deepEqual(missing, []);
  for (const [language, locale] of LOCALES.slice(1)) {
    const l = load(language);
    assert.equal(l.DASH.locale, locale);
    for (const s of found) {
      if (/%\d/.test(s)) continue;
      const hit = l.DASH.lookup(l.DASH.norm(s), null);
      assert.ok(hit && hit !== s, `${locale}: "${s}"`);
    }
  }
});

test('times and relative dates follow the page language, with Western digits in Arabic', () => {
  const now = Date.UTC(2026, 11, 16, 12, 0, 0);
  assert.equal(EN.eiAgo(now - 10_000, now, 'en'), 'now');
  assert.equal(EN.eiAgo(now - 5 * 60_000, now, 'en'), '5 minutes ago');
  assert.equal(EN.eiAgo(now - 3 * 3_600_000, now, 'en'), '3 hours ago');
  assert.equal(EN.eiAgo(now - 86_400_000, now, 'en'), 'yesterday');
  assert.match(EN.eiAgo(now - 5 * 60_000, now, 'pt-BR'), /5 minutos/);
  assert.match(EN.eiAgo(now - 5 * 60_000, now, 'ar'), /5/);
  assert.doesNotMatch(EN.eiAgo(now - 5 * 60_000, now, 'ar') + EN.eiWhen(now, 'ar'), /[٠-٩]/);
  assert.match(EN.eiWhen(now, 'en'), /Dec/);
});

test('the confirmation checklist shows what the file holds, and stays open when it is unknown', () => {
  const withProgs = EN.eiChecklistHtml({library: false, programs: [{name: 'jellyfin', version: '10.10.6-r0'}]});
  assert.match(withProgs, /Data — settings and database replaced from the file/);
  assert.match(withProgs, /Programs — restored from the file/);
  assert.match(withProgs, /jellyfin 10\.10\.6-r0/);
  assert.doesNotMatch(withProgs, /Library — merged/);
  const bare = EN.eiChecklistHtml({library: true, programs: []});
  assert.match(bare, /Programs — none in this file/);
  assert.match(bare, /Library — merged into the module’s library/);
  const unknown = EN.eiChecklistHtml(null);
  assert.match(unknown, /The phone reads the file to check what it holds/);
  assert.doesNotMatch(unknown, /restored from the file|none in this file/);
  for (const h of [withProgs, bare, unknown]) {
    assert.match(h, /If the module isn’t installed, it is installed first\./);
    assert.doesNotMatch(h, /undefined/);
  }
});

test('eiReadMeta reads the metadata from the first tar entry, and nothing else', async () => {
  // A real gzipped tar with the metadata as its first entry, exactly what an export writes.
  const tarEntry = (name, body) => {
    const head = Buffer.alloc(512);
    head.write(name, 0);
    head.write(body.length.toString(8).padStart(11, '0') + '\0', 124);
    head[156] = 0x30;
    return Buffer.concat([head, body, Buffer.alloc((512 - (body.length % 512)) % 512)]);
  };
  const asFile = buf => ({stream: () => new Blob([buf]).stream()});
  const meta = JSON.stringify({format: 1, module: 'jellyfin', name: 'Jellyfin', time: 1, library: true, roots: ['data0', 'rootfs'],
    programs: {arch: 'aarch64', packages: [{name: 'jellyfin', version: '10.10.6-r0'}]}});
  const good = zlib.gzipSync(Buffer.concat([tarEntry('homedroid-export.json', Buffer.from(meta)), tarEntry('data0/db.sqlite', Buffer.from('rows'))]));
  const ctx = vm.createContext({DecompressionStream, TextDecoder, Uint8Array, JSON});
  vm.runInContext(helpers, ctx);
  const read = (buf, metaName) => vm.runInContext(`eiReadMeta(this.f, ${JSON.stringify(metaName || null)})`, Object.assign(ctx, {f: asFile(buf)}));
  const got = await read(good);
  assert.equal(got.module, 'jellyfin');
  assert.deepEqual(plain(got.programs.packages), [{name: 'jellyfin', version: '10.10.6-r0'}]);
  assert.equal(await read(zlib.gzipSync(tarEntry('other.txt', Buffer.from('x')))), null, 'not our metadata first');
  assert.equal(await read(good.subarray(0, 100)), null, 'truncated file');
  assert.equal(await read(Buffer.from('not a gzip')), null, 'not a gzip at all');
  // A browser without DecompressionStream answers null instead of throwing.
  const bare = vm.createContext({TextDecoder, Uint8Array, JSON});
  vm.runInContext(helpers, bare);
  assert.equal(await vm.runInContext('eiReadMeta(this.f, null)', Object.assign(bare, {f: asFile(good)})), null);
});

/** The page section in node:vm with a small stand-in DOM, talking to [calls] instead of the phone. */
const FILES = [{name: 'jellyfin-20261216T033000Z.tar.gz', time: Date.UTC(2026, 11, 16, 3, 30), bytes: 25165824},
  {name: 'jellyfin-20261215T033000Z.tar.gz', time: Date.UTC(2026, 11, 15, 3, 30), bytes: 24117248}];
function page(language, {fail, running = false, modules, files, job, uploadError} = {}) {
  const calls = [], toasts = [], asks = [], uploads = [], listeners = {};
  // Like the real page, #eiFiles only exists inside the import form, which is drawn only when a module is installed;
  // the stand-in $ must answer null for it otherwise, or a null-element bug stays hidden here.
  const nodes = new Proxy({}, {get: (t, k) => {
    if (k === '#eiFiles' && !(t['#eiImport']?.innerHTML || '').includes('id="eiFiles"')) return null;
    return t[k] ||= {innerHTML: '', _html: null, textContent: '', style: {}, click() {}};
  }});
  const state = {
    names: {jellyfin: 'Jellyfin', filex: 'filex', ntfy: 'ntfy', sonarr: 'Sonarr'},
    modules: modules ?? [{id: 'jellyfin', name: 'Jellyfin', library: true, programs: true}, {id: 'filex', name: 'filex', library: false}, {id: 'ntfy', name: 'ntfy', library: false}],
    volumes: [{label: 'Phone storage', path: '/storage/emulated/0', removable: false, free: 98e9, needsAccess: false},
      {label: 'USB drive', path: '/storage/7A1B-22F0', removable: true, free: 12e9, needsAccess: true}],
    folder: 'Homedroid exports', ext: 'tar.gz', metaName: 'homedroid-export.json', format: 1, running,
  };
  const box = vm.createContext({
    navigator: {language}, localStorage: {getItem: () => null}, MutationObserver: class { observe() {} takeRecords() { return []; } }, Intl, Date, Promise, Object, JSON, Math, Array, Set, String, Number,
    document: {documentElement: {lang: 'en', dir: 'ltr'}, body: {nodeType: 1, matches: () => false, closest: () => null, getAttribute: () => null, childNodes: [], firstElementChild: null}, title: 'Homedroid',
      addEventListener: (type, fn) => { listeners[type] = fn; }},
    $: sel => nodes[sel], esc, icon: n => `<svg data-icon="${n}"></svg>`,
    setHTML: (node, h) => { if (node._html === h) return false; node._html = h; node.innerHTML = h; return true; },
    notice: (kind, text) => `<div class="notice ${kind}">${text}</div>`, mailBullets: items => `<ul>${items.map(i => `<li>${i}</li>`).join('')}</ul>`,
    bytes: n => `${(n / 1048576).toFixed(0)} MB`, renderJob: (j, el) => { el.job = j; }, toast: (m, bad = false) => toasts.push([m, bad]), refresh: () => calls.push(['refresh']),
    apiBase: () => '/api/', location: {href: ''},
    fetch: async (url, o = {}) => { uploads.push([url, o]); if (uploadError) throw Object.assign(new Error(uploadError), {}); return {ok: true, statusText: 'OK', json: async () => ({ok: true})}; },
    registerPage: (id, fn, ms) => { box.registered = [id, ms]; }, ACT: {}, INP: {}, CHG: {},
    ask: async o => { asks.push(o); return box.answer; },
    api: async (path, o = {}) => {
      calls.push([path, o.method || 'GET', o.body]);
      if (path === 'job') return job ?? {running: false, title: null, log: []};
      if (path.startsWith('export-import/files')) {
        if (fail && o.method === 'POST') throw Object.assign(new Error('English from the phone'), fail);
        return {files: files ?? FILES};
      }
      if (fail && o.method === 'POST') throw Object.assign(new Error('English from the phone'), fail);
      return structuredClone(state);
    },
  });
  vm.runInContext(`${copySection}\n${helpers}\n${pageCode}\nthis.P = {ei, renderExportImport, eiExportHtml, eiImportHtml, eiFilesHtml, eiHowHtml};`, box);
  box.answer = null;
  return {box, nodes, calls, toasts, asks, uploads, listeners, P: box.P, ACT: box.ACT, CHG: box.CHG, state};
}
/** The stand-in form elements the page reads when an action runs. */
function forms(p, {module = 'jellyfin', library = false, programs = false, volume = '/storage/7A1B-22F0', folder = 'exports'} = {}) {
  p.nodes['#eiExportForm'] = {elements: {module: {value: module}, library: {checked: library}, programs: {checked: programs}, volume: {value: volume}, folder: {value: folder}}};
  p.nodes['#eiImportForm'] = {elements: {module: {value: module}, volume: {value: volume}, folder: {value: folder}}};
}

test('the page is drawn in each language: export form, import form and how it works', async () => {
  for (const [language, locale] of LOCALES) {
    const p = page(language);
    await p.P.renderExportImport();
    const head = p.nodes['#eiHead'].innerHTML, ex = p.nodes['#eiExport'].innerHTML, im = p.nodes['#eiImport'].innerHTML, how = p.nodes['#eiHow'].innerHTML;
    const all = head + ex + im + how;
    assert.deepEqual(plain(p.box.registered), ['export-import', 4000]);
    assert.match(ex, /name="module"/); assert.match(ex, /<option value="jellyfin" selected translate="no">Jellyfin<\/option>/);
    assert.match(ex, /id="eiExLib" style="">/); assert.match(ex, /name="library"/);
    assert.match(ex, /id="eiExProg" style="">/); assert.match(ex, /name="programs"/);
    assert.match(ex, /<option value="\/storage\/emulated\/0" selected translate="no">Phone storage · /);
    assert.match(ex, /<option value="\/storage\/7A1B-22F0"  translate="no">USB drive · [\d.]+ MB/);
    if (locale === 'en') assert.match(ex, /USB drive · [\d.]+ MB free · needs All files access/);
    assert.match(ex, /data-act="eiExport"/); assert.match(ex, /data-act="eiDownload"/);
    assert.match(im, /data-act="eiPick"/); assert.match(im, /id="eiFile" accept="\.tar\.gz/); assert.match(im, /data-act="eiShowFiles"/);
    assert.match(how, /Homedroid exports\/&lt;module&gt;\//);
    assert.doesNotMatch(all, /undefined|\[object|NaN/, locale);
    assert.doesNotMatch(all, /[٠-٩]/, `${locale} digits`);
    if (locale !== 'en') assert.match(ex, /Unidade|القرص|Диск|drive|unidad/i, locale);
  }
});

test('names, paths and file names are marked as data so they are never translated', async () => {
  const p = page('ru-RU'); await p.P.renderExportImport();
  const ex = p.nodes['#eiExport'].innerHTML;
  assert.match(ex, /<option value="jellyfin" selected translate="no">Jellyfin<\/option>/);
  assert.match(ex, /translate="no">Phone storage/);
  const withFiles = page('ru-RU'); await withFiles.P.renderExportImport();
  withFiles.P.ei.showFiles = true; withFiles.P.ei.files = FILES; // the list survives the next poll once opened
  await withFiles.P.renderExportImport();
  const files = withFiles.nodes['#eiFiles'].innerHTML;
  assert.match(files, /class="hint mono ellipsis" dir="ltr" translate="no">jellyfin-20261216T033000Z\.tar\.gz/);
  assert.match(files, /data-act="eiImportFile" data-file="jellyfin-20261216T033000Z\.tar\.gz"/);
});

test('a running job shows the notice; no modules shows how to start without touching the missing file list', async () => {
  const p = page('en', {running: true}); await p.P.renderExportImport();
  assert.match(p.nodes['#eiHead'].innerHTML, /notice info/); assert.match(p.nodes['#eiHead'].innerHTML, /Only the module being exported or imported is stopped/);
  // With no modules the import form (and its #eiFiles) is not drawn: rendering must not throw on the missing element.
  const none = page('en', {modules: []});
  assert.equal(none.nodes['#eiFiles'], null, 'the stand-in DOM has no #eiFiles without the form');
  await none.P.renderExportImport();
  assert.match(none.nodes['#eiExport'].innerHTML, /Install a module first to export it\./);
  assert.doesNotMatch(none.nodes['#eiImport'].innerHTML, /eiImportForm/);
});

test('switching the module shows or hides the library and programs checkboxes, and changing the import form clears the file list', async () => {
  const p = page('en'); await p.P.renderExportImport();
  p.nodes['#eiExLib'] = {style: {}}; p.nodes['#eiExProg'] = {style: {}};
  p.CHG.eiExChange({elements: {module: {value: 'filex'}, library: {checked: true}, programs: {checked: true}}});
  assert.equal(p.nodes['#eiExLib'].style.display, 'none');
  assert.equal(p.nodes['#eiExProg'].style.display, 'none', 'filex has no programs');
  p.CHG.eiExChange({elements: {module: {value: 'jellyfin'}, library: {checked: false}, programs: {checked: true}}});
  assert.equal(p.nodes['#eiExLib'].style.display, '');
  assert.equal(p.nodes['#eiExProg'].style.display, '', 'jellyfin is an Alpine module');
  // An older state without the programs field must not break the switch.
  const old = page('en', {modules: [{id: 'jellyfin', name: 'Jellyfin'}]}); await old.P.renderExportImport();
  old.nodes['#eiExProg'] = {style: {}};
  old.CHG.eiExChange({elements: {module: {value: 'jellyfin'}, library: {checked: false}, programs: {checked: false}}});
  assert.equal(old.nodes['#eiExProg'].style.display, 'none');
  p.P.ei.showFiles = true; p.P.ei.files = FILES;
  p.CHG.eiImChange();
  assert.equal(p.P.ei.showFiles, false); assert.equal(p.P.ei.files, null); assert.equal(p.nodes['#eiFiles'].innerHTML, '');
});

test('Export posts the form to the phone and Download points the browser at the stream', async () => {
  const p = page('pt-BR'); await p.P.renderExportImport(); forms(p);
  await p.ACT.eiExport();
  assert.deepEqual(plain(p.calls.findLast(c => c[0] === 'export-import/export')), ['export-import/export', 'POST', {module: 'jellyfin', library: false, programs: false, destination: '/storage/7A1B-22F0/exports'}]);
  assert.deepEqual(p.toasts.at(-1), ['Exportação iniciada', false]);
  assert.ok(p.calls.some(c => c[0] === 'refresh'));
  p.ACT.eiDownload();
  assert.equal(p.box.location.href, '/api/export-import/download?module=jellyfin&library=0&programs=0');
  forms(p, {library: true, programs: true}); p.ACT.eiDownload();
  assert.equal(p.box.location.href, '/api/export-import/download?module=jellyfin&library=1&programs=1');
  // Missing values are caught before anything is sent.
  const before = p.calls.length;
  forms(p, {module: ''}); await p.ACT.eiExport(); p.ACT.eiDownload();
  assert.equal(p.calls.length, before); assert.deepEqual(p.toasts.at(-1), ['Escolha um módulo', true]);
  forms(p, {volume: ''}); await p.ACT.eiExport();
  assert.equal(p.calls.length, before); assert.deepEqual(p.toasts.at(-1), ['Escolha onde salvar a exportação', true]);
});

test('Show exports lists the folder, and Import of a listed file asks for the typed name first', async () => {
  const p = page('en'); await p.P.renderExportImport(); forms(p);
  await p.ACT.eiShowFiles();
  assert.ok(p.calls.some(c => c[0] === 'export-import/files?module=jellyfin&destination=' + encodeURIComponent('/storage/7A1B-22F0/exports')));
  const files = p.nodes['#eiFiles'].innerHTML;
  assert.equal((files.match(/data-act="eiImportFile"/g) || []).length, 2);
  assert.match(files, /jellyfin-20261216T033000Z\.tar\.gz/);
  const b = {dataset: {file: 'jellyfin-20261216T033000Z.tar.gz'}};
  await p.ACT.eiImportFile(b);
  assert.equal(p.asks.length, 1); assert.equal(p.asks[0].danger, true); assert.equal(p.asks[0].title, 'Import Jellyfin?'); assert.equal(p.asks[0].input.placeholder, 'Jellyfin');
  assert.match(p.asks[0].html, /Data — settings and database replaced from the file/);
  assert.match(p.asks[0].html, /The phone reads the file to check what it holds/, 'the fixture listing carries no metadata: the checklist stays open');
  assert.ok(!p.calls.some(c => c[0] === 'export-import/import-file'), 'cancelled: nothing sent');
  p.box.answer = {value: 'jellyfin'};
  await p.ACT.eiImportFile(b);
  assert.deepEqual(plain(p.calls.findLast(c => c[0] === 'export-import/import-file')), ['export-import/import-file', 'POST', {module: 'jellyfin', destination: '/storage/7A1B-22F0/exports', file: 'jellyfin-20261216T033000Z.tar.gz', confirm: 'jellyfin'}]);
  assert.deepEqual(p.toasts.at(-1), ['Import started', false]);
  const ru = page('ru-RU'); forms(ru); ru.box.answer = null; await ru.P.renderExportImport();
  await ru.ACT.eiShowFiles(); await ru.ACT.eiImportFile(b);
  assert.equal(ru.asks[0].title, 'Импортировать «Jellyfin»?');
});

test('the confirmation lists what the chosen file holds: programs, library or neither', async () => {
  const withProgs = [{name: 'jellyfin-20261216T033000Z.tar.gz', time: Date.UTC(2026, 11, 16, 3, 30), bytes: 25165824, library: true,
    programs: [{name: 'jellyfin', version: '10.10.6-r0'}, {name: 'jellyfin-web', version: '10.10.6-r0'}]}];
  const p = page('en', {files: withProgs}); forms(p); await p.P.renderExportImport();
  await p.ACT.eiShowFiles();
  await p.ACT.eiImportFile({dataset: {file: withProgs[0].name}});
  assert.match(p.asks[0].html, /Programs — restored from the file/);
  assert.match(p.asks[0].html, /jellyfin 10\.10\.6-r0, jellyfin-web 10\.10\.6-r0/, 'the packages are shown as data');
  assert.match(p.asks[0].html, /Library — merged into the module’s library/);
  assert.doesNotMatch(p.asks[0].html, /none in this file/);
  // A file without programs says so instead.
  const bare = page('en', {files: [{...withProgs[0], programs: [], library: false}]}); forms(bare); await bare.P.renderExportImport();
  await bare.ACT.eiShowFiles();
  await bare.ACT.eiImportFile({dataset: {file: withProgs[0].name}});
  assert.match(bare.asks[0].html, /Programs — none in this file/);
  assert.doesNotMatch(bare.asks[0].html, /Library — merged/);
});

test('an empty folder and a failed listing are shown as such', async () => {
  const empty = page('en', {files: []}); forms(empty); await empty.P.renderExportImport();
  await empty.ACT.eiShowFiles();
  assert.match(empty.nodes['#eiFiles'].innerHTML, /No export files found in the folder\./);
  const p2 = page('en'); forms(p2); await p2.P.renderExportImport();
  // The listing call is the only one left: make the phone unreachable for it.
  p2.box.api = async () => { throw new Error('drive unplugged'); };
  await p2.ACT.eiShowFiles();
  assert.match(p2.nodes['#eiFiles'].innerHTML, /color:var\(--bad\)" translate="no">drive unplugged/);
});

test('the upload goes from the file picker straight to the phone as the request body', async () => {
  const p = page('en'); await p.P.renderExportImport(); forms(p);
  const file = {name: 'jellyfin-20261216T033000Z.tar.gz', size: 1024};
  await p.listeners.change({target: {id: 'eiFile', files: [file]}});
  assert.equal(p.asks.length, 1); assert.equal(p.asks[0].title, 'Import Jellyfin?');
  assert.match(p.asks[0].html, /The phone reads the file to check what it holds/, 'the stand-in file cannot be read here; the checklist stays open');
  assert.ok(!p.uploads.length, 'cancelled: nothing uploaded');
  p.box.answer = {value: 'jellyfin'};
  await p.listeners.change({target: {id: 'eiFile', files: [file]}});
  assert.equal(p.uploads.length, 1);
  assert.equal(p.uploads[0][0], '/api/export-import/import?module=jellyfin&confirm=jellyfin');
  assert.equal(p.uploads[0][1].method, 'POST'); assert.equal(p.uploads[0][1].body, file);
  assert.equal(p.nodes['#eiFileName'].textContent, 'jellyfin-20261216T033000Z.tar.gz');
  assert.deepEqual(p.toasts.at(-1), ['Import started', false]);
  // Another file input (not ours) is ignored.
  const before = p.uploads.length;
  await p.listeners.change({target: {id: 'other', files: [file]}});
  assert.equal(p.uploads.length, before);
  // A failing upload is shown as a toast.
  const bad = page('en', {uploadError: 'upload failed'}); forms(bad); await bad.P.renderExportImport();
  bad.box.answer = {value: 'jellyfin'};
  await bad.listeners.change({target: {id: 'eiFile', files: [file]}});
  assert.deepEqual(bad.toasts.at(-1), ['upload failed', true]);
});

test('a failure from the phone is shown as a toast', async () => {
  const p = page('en', {fail: {status: 409, data: {}}});
  await p.P.renderExportImport(); forms(p);
  await p.ACT.eiExport();
  assert.deepEqual(p.toasts.at(-1), ['English from the phone', true]);
});

// ---- the mock server ----

async function mock(t) {
  const server = createMockServer({log() {}, delayMs: 5, jobStepMs: 60});
  await new Promise(r => server.listen(0, '127.0.0.1', r)); t.after(() => server.close());
  const base = `http://127.0.0.1:${server.address().port}`;
  const login = await fetch(base + '/api/login', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({password: 'demo'})});
  const cookie = login.headers.get('set-cookie').split(';')[0];
  const request = async (path, method = 'GET', body) => {
    const res = await fetch(base + '/api/' + path, {method, headers: {cookie, 'X-Homedroid-Request': '1', ...(body ? {'Content-Type': 'application/json'} : {})}, body: body ? JSON.stringify(body) : undefined});
    return {status: res.status, data: await res.json().catch(() => null)};
  };
  const upload = async (path, buf) => {
    const res = await fetch(base + '/api/' + path, {method: 'POST', headers: {cookie, 'X-Homedroid-Request': '1', 'Content-Type': 'application/octet-stream'}, body: buf});
    return {status: res.status, data: await res.json().catch(() => null)};
  };
  const idle = async () => { for (let i = 0; i < 200; i++) { if (!(await request('job')).data.running) return; await new Promise(r => setTimeout(r, 10)); } assert.fail('job did not finish'); };
  return {base, request, upload, idle, cookie};
}
const EXPORT = {module: 'jellyfin', library: false, destination: '/storage/7A1B-22F0/exports'};

test('mock: defaults, then exports are validated like ExportImportCore does', async t => {
  const m = await mock(t);
  const first = (await m.request('export-import')).data;
  assert.equal(first.folder, 'Homedroid exports'); assert.equal(first.ext, 'tar.gz'); assert.equal(first.metaName, 'homedroid-export.json'); assert.equal(first.format, 1);
  assert.ok(first.volumes.some(v => v.path === '/storage/7A1B-22F0' && v.removable)); assert.ok(first.modules.some(x => x.id === 'jellyfin'));
  assert.equal(first.names.jellyfin, 'Jellyfin');
  // The programs flag follows the catalog: apk-kind modules have them, others do not.
  const cat = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'));
  for (const m of first.modules) {
    const def = cat.find(a => a.id === m.id);
    assert.equal(m.programs, def.update?.kind === 'apk' && !!def.update.packages?.length, m.id);
  }
  assert.equal(first.modules.find(x => x.id === 'jellyfin').programs, true);
  assert.equal(first.modules.find(x => x.id === 'minecraft').programs, false);
  for (const [patch, code, text] of [[{module: 'nope'}, 404, /no module called nope/], [{module: 'sonarr'}, 409, /isn't installed/],
    [{destination: ''}, 400, /where to save/], [{destination: '/etc'}, 409, /isn't on a drive/], [{destination: 'relative'}, 409, /isn't on a drive/],
    [{destination: '/storage/7A1B-22F0/../emulated/0'}, 409, /isn't on a drive/], [{destination: '/storage/7A1B-22F0/gone'}, 409, /drive connected/],
    [{destination: '/storage/ABCD-1234'}, 409, /All files access/]]) {
    const r = await m.request('export-import/export', 'POST', {...EXPORT, ...patch}); assert.equal(r.status, code, JSON.stringify(patch)); assert.match(r.data.error, text);
  }
});

test('mock: an export runs as a job and its file is listed', async t => {
  const m = await mock(t);
  assert.deepEqual((await m.request('export-import/files?module=jellyfin&destination=' + encodeURIComponent(EXPORT.destination))).data.files, []);
  assert.equal((await m.request('export-import/files?module=../x')).status, 400);
  const started = await m.request('export-import/export', 'POST', EXPORT);
  assert.equal(started.status, 200);
  const busy = await m.request('export-import/export', 'POST', EXPORT); assert.equal(busy.status, 409); assert.match(busy.data.error, /Another job/);
  assert.equal((await m.request('export-import')).data.running, true);
  assert.match((await m.request('job')).data.title, /Exporting Jellyfin/);
  await m.idle();
  assert.equal((await m.request('export-import')).data.running, false);
  const files = (await m.request('export-import/files?module=jellyfin&destination=' + encodeURIComponent(EXPORT.destination))).data.files;
  assert.equal(files.length, 1); assert.match(files[0].name, /^jellyfin-\d{8}T\d{6}Z\.tar\.gz$/); assert.ok(files[0].bytes > 0);
  assert.ok(files[0].time > 0);
  assert.deepEqual(files[0].programs, [], 'a data-only export carries no programs');
});

test('mock: exporting with programs collects the packages and lists them with the file', async t => {
  const m = await mock(t);
  assert.equal((await m.request('export-import/export', 'POST', {...EXPORT, programs: true})).status, 200);
  await m.idle();
  const log = (await m.request('job')).data.log;
  assert.ok(log.some(l => /Collecting Jellyfin's programs/.test(l)), 'the job collects the packages');
  const files = (await m.request('export-import/files?module=jellyfin&destination=' + encodeURIComponent(EXPORT.destination))).data.files;
  assert.deepEqual(files[0].programs, ['jellyfin', 'jellyfin-web', 'jellyfin-ffmpeg', 'fontconfig', 'font-dejavu', 'harfbuzz']
    .map(name => ({name, version: `${name}-1.0-r0`})));
  assert.equal(files[0].library, false);
  // A module whose programs are not Alpine packages refuses.
  const cat = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'));
  const apkIds = new Set(cat.filter(a => a.update?.kind === 'apk').map(a => a.id));
  const nonApk = (await m.request('export-import')).data.modules.find(x => !apkIds.has(x.id));
  assert.ok(nonApk, 'the mock has a non-apk module installed');
  const r = await m.request('export-import/export', 'POST', {module: nonApk.id, programs: true, destination: EXPORT.destination});
  assert.equal(r.status, 409); assert.match(r.data.error, /not Alpine packages/);
});

test('mock: a full drive fails the job; the download streams a gzip and checks the module', async t => {
  const m = await mock(t);
  await m.request('export-import/export', 'POST', {...EXPORT, destination: '/storage/7A1B-22F0/full'});
  await m.idle();
  assert.match((await m.request('job')).data.error, /Not enough space/);
  assert.deepEqual((await m.request('export-import/files?module=jellyfin&destination=' + encodeURIComponent('/storage/7A1B-22F0/full'))).data.files, [], 'nothing was written');
  const res = await fetch(m.base + '/api/export-import/download?module=jellyfin', {headers: {cookie: m.cookie}});
  assert.equal(res.status, 200);
  const buf = Buffer.from(await res.arrayBuffer());
  assert.equal(buf.subarray(0, 2).toString('hex'), '1f8b', 'a gzip body');
  assert.match(res.headers.get('content-type') || '', /octet-stream|gzip/);
  assert.equal((await m.request('export-import/download?module=nope')).status, 404);
  const mods = (await m.request('modules')).data.apps;
  const spare = mods.find(a => !a.installed);
  assert.ok(spare);
  assert.equal((await m.request(`export-import/download?module=${spare.id}`)).status, 409);
});

test('mock: the download with programs carries them in its metadata', async t => {
  const m = await mock(t);
  const grab = async url => JSON.parse(zlib.gunzipSync(Buffer.from(await (await fetch(m.base + url, {headers: {cookie: m.cookie}})).arrayBuffer())));
  const plainMeta = await grab('/api/export-import/download?module=jellyfin');
  assert.equal(plainMeta.programs, undefined);
  assert.deepEqual(plainMeta.roots, ['data0']);
  const progMeta = await grab('/api/export-import/download?module=jellyfin&programs=1');
  assert.ok(progMeta.programs.arch);
  assert.deepEqual(progMeta.programs.packages.map(x => x.name), ['jellyfin', 'jellyfin-web', 'jellyfin-ffmpeg', 'fontconfig', 'font-dejavu', 'harfbuzz']);
  assert.ok(progMeta.roots.includes('rootfs'));
  // A module without Alpine packages refuses to stream them.
  const cat = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'));
  const apkIds = new Set(cat.filter(a => a.update?.kind === 'apk').map(a => a.id));
  const nonApk = (await m.request('export-import')).data.modules.find(x => !apkIds.has(x.id));
  const res = await fetch(m.base + `/api/export-import/download?module=${nonApk.id}&programs=1`, {headers: {cookie: m.cookie}});
  assert.equal(res.status, 409);
});

test('mock: import-file needs the typed name and a listed file, then runs as a job', async t => {
  const m = await mock(t);
  await m.request('export-import/export', 'POST', EXPORT); await m.idle();
  const files = (await m.request('export-import/files?module=jellyfin&destination=' + encodeURIComponent(EXPORT.destination))).data.files;
  const ask = (patch = {}) => m.request('export-import/import-file', 'POST', {module: 'jellyfin', destination: EXPORT.destination, file: files[0].name, confirm: 'Jellyfin', ...patch});
  assert.equal((await ask({confirm: ''})).status, 400); assert.equal((await ask({confirm: 'Jelly'})).status, 400);
  assert.equal((await ask({module: 'nope'})).status, 404);
  assert.equal((await ask({destination: ''})).status, 400);
  for (const file of ['', '../x.tar.gz', 'jellyfin-20200101T000000Z.tar.gz']) assert.equal((await ask({file})).status, 404, file);
  const started = await ask({confirm: ' jellyfin '}); assert.equal(started.status, 200);
  assert.equal((await ask()).status, 409, 'a job is running');
  assert.match((await m.request('job')).data.title, /Importing Jellyfin/);
  await m.idle();
  const mods = (await m.request('modules')).data.apps;
  assert.ok(mods.find(a => a.id === 'jellyfin').installed, 'the module is still installed after the import');
});

test('mock: importing a file with programs restores them first', async t => {
  const m = await mock(t);
  await m.request('export-import/export', 'POST', {...EXPORT, programs: true}); await m.idle();
  const files = (await m.request('export-import/files?module=jellyfin&destination=' + encodeURIComponent(EXPORT.destination))).data.files;
  assert.equal((await m.request('export-import/import-file', 'POST', {module: 'jellyfin', destination: EXPORT.destination, file: files[0].name, confirm: 'jellyfin'})).status, 200);
  await m.idle();
  const log = (await m.request('job')).data.log;
  assert.ok(log.some(l => /^Restoring Jellyfin's programs: jellyfin /.test(l)), 'the job restores the packages');
  assert.ok(log.findIndex(l => /Restoring/.test(l)) < log.findIndex(l => /Replacing/.test(l)), 'programs go back before the data');
});

test('mock: an uploaded import checks the confirm and streams the body through', async t => {
  const m = await mock(t);
  const tar = Buffer.from('1f8b0800000000000003', 'hex');
  const url = 'export-import/import?module=jellyfin&confirm=Jellyfin';
  assert.equal((await m.upload(url, tar)).status, 200);
  assert.match((await m.request('job')).data.title, /Importing Jellyfin/);
  await m.idle();
  assert.equal((await m.upload('export-import/import?module=jellyfin&confirm=', tar)).status, 400);
  assert.equal((await m.upload('export-import/import?module=nope&confirm=x', tar)).status, 404);
  assert.equal((await m.upload('export-import/import?module=jellyfin&confirm=Jellyfin', Buffer.alloc(0))).status, 400);
});

test('mock: importing a missing module installs it first', async t => {
  const m = await mock(t);
  const mods = (await m.request('modules')).data.apps;
  const spare = mods.find(a => !a.installed);
  assert.ok(spare);
  const tar = Buffer.from('1f8b0800000000000003', 'hex');
  assert.equal((await m.upload(`export-import/import?module=${spare.id}&confirm=${encodeURIComponent(spare.name)}`, tar)).status, 200);
  await new Promise(r => setTimeout(r, 80)); // let the job log a step or two
  const log = (await m.request('job')).data.log;
  assert.ok(log.some(l => l.startsWith('Installing ')), 'the job installs first');
  await m.idle();
  assert.ok((await m.request('modules')).data.apps.find(a => a.id === spare.id).installed);
});

test('mock: the page is served on its own path, is per phone, and unknown endpoints are 404', async t => {
  const m = await mock(t);
  const solo = await fetch(m.base + '/export-import'); assert.equal(solo.status, 200); assert.match(await solo.text(), /data-view="export-import"/);
  assert.equal((await m.request('export-import/unknown', 'POST', {})).status, 404);
  const cluster = (await m.request('cluster')).data;
  if (cluster.members.length) {
    const other = cluster.members.find(x => x.online);
    if (other) { const r = await m.request(`nodes/${other.id}/export-import`); assert.equal(r.status, 200); assert.equal(r.data.folder, 'Homedroid exports'); }
  }
});
