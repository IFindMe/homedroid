// Run with node --test tests/dashboard-prefs.test.cjs (no dependencies).
// Covers the pure "Layout" script section (prefs schema, migration, OLED care), the theme tokens in the
// stylesheet (WCAG AA), and the phone sync of GET/PUT /api/ui/prefs. The dashboard has no widget grid
// any more: Vitals is the only thing on it, so prefs carry no dashboards.
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
const script = html.split('<script>')[1].split('</script>')[0];
const layout = script.slice(script.indexOf('// ---- Layout'), script.indexOf('// ---- end Layout'));
const L = vm.createContext({URL, console});
vm.runInContext(layout + '\nthis.api = {PREFS_V, PREFS_MAX_BYTES, SKINS, LAYOUTS, PRESETS, defaultPrefs, sanitizePrefs, migratePrefs, resolveSkin, resolveAccent, ensureContrast, contrast, mixHex, onColor, orderNav, moveItem, shiftOffset, idleMinutes, idleStage, driftPosition, wantsWakeLock, formatTemp, formatClock, applyPreset, prefsBytes, safeUrl, FONT_UI, FONT_HEAD, FONT_MONO};', L);
const plain = x => x === undefined ? x : JSON.parse(JSON.stringify(x)); // results come from another realm: compare them as plain data
const A = Object.fromEntries(Object.entries(L.api).map(([k, v]) => [k, typeof v === 'function' ? (...a) => plain(v(...a)) : plain(v)]));

test('defaults survive sanitizing unchanged and are versioned', () => {
  const d = A.defaultPrefs();
  assert.equal(d.v, 1);
  assert.deepEqual(A.sanitizePrefs(JSON.parse(JSON.stringify(d))), d);
  assert.ok(!('dash' in d), 'the widget dashboards are gone: the page is Vitals only');
  assert.ok(!('dash' in A.sanitizePrefs({dash: {list: [{id: 'a', widgets: [{type: 'vitals'}]}]}})), 'old saved dashboards are dropped, not kept');
  assert.ok(A.prefsBytes(d) < A.PREFS_MAX_BYTES / 20);
});
test('migration: nothing, garbage, the legacy theme key and unversioned prefs', () => {
  assert.deepEqual(A.migratePrefs(null), A.defaultPrefs());
  assert.deepEqual(A.migratePrefs([1, 2]), A.defaultPrefs());
  assert.deepEqual(A.migratePrefs('x'), A.defaultPrefs());
  const legacy = A.migratePrefs(undefined, 'light');
  assert.equal(legacy.theme.mode, 'fixed'); assert.equal(legacy.theme.skin, 'homedroid-light');
  assert.equal(A.migratePrefs({}, 'auto').theme.mode, 'system');
  const v0 = A.migratePrefs({theme: 'dark', layout: {shell: 'rail'}});
  assert.equal(v0.v, 1); assert.equal(v0.theme.skin, 'homedroid-dark'); assert.equal(v0.layout.shell, 'rail');
  const future = A.migratePrefs({v: 7, layout: {shell: 'kiosk'}, somethingNew: {a: 1}});
  assert.equal(future.v, 1); assert.equal(future.layout.shell, 'kiosk'); assert.ok(!('somethingNew' in future));
});
test('validation clamps every field to its allowed values', () => {
  const p = A.sanitizePrefs({theme: {mode: 'x', skin: 'nope', accent: 'url(javascript:1)', radius: 'round', density: 9, shadow: {}, bg: 'sparkle'},
    font: {ui: 'comic', scale: 400, lh: 'huge', hw: 123, uiCustom: 'Evil"; background:url(x)', tnum: 0}, layout: {shell: 'x', width: 'x', overview: 'x', sidebar: 'x'},
    oled: {idleMin: 9999, shift: 'yes'}, units: {clock: '99', temp: 'k', bytes: 'z'}, motion: 'x', nav: {title: 'x'.repeat(200), hidden: 'a', links: [{label: 'x', url: 'javascript:alert(1)'}, {label: 'ok', url: 'https://example.com/a'}]}});
  const d = A.defaultPrefs();
  assert.equal(p.theme.skin, d.theme.skin); assert.equal(p.theme.accent, ''); assert.equal(p.theme.radius, 'rounded');
  assert.equal(p.font.ui, 'system'); assert.equal(p.font.scale, 125); assert.equal(p.font.hw, 650); assert.equal(p.font.uiCustom, 'Evil backgroundurlx'); // no quotes, colons, parentheses or semicolons survive
  assert.equal(p.font.tnum, false); assert.equal(p.layout.shell, 'sidebar'); assert.equal(p.oled.idleMin, 120); assert.equal(p.oled.shift, true);
  assert.equal(p.units.clock, '24'); assert.equal(p.units.bytes, 'legacy'); assert.equal(p.nav.title.length, 40);
  assert.deepEqual(p.nav.hidden, []); assert.deepEqual(p.nav.links.map(l => l.url), ['https://example.com/a']);
  assert.equal(A.sanitizePrefs({theme: {accent: '#ABCDEF'}}).theme.accent, '#abcdef');
});
test('system mode follows the light/dark pair; fixed mode ignores the device', () => {
  const p = A.defaultPrefs(); p.theme.light = 'paper'; p.theme.dark = 'midnight';
  assert.equal(A.resolveSkin(p, true), 'midnight'); assert.equal(A.resolveSkin(p, false), 'paper');
  p.theme.mode = 'fixed'; p.theme.skin = 'oled';
  assert.equal(A.resolveSkin(p, false), 'oled');
  assert.equal(A.sanitizePrefs({theme: {light: 'oled', dark: 'paper'}}).theme.light, 'homedroid-light'); // pairs keep their nature
});
test('accent colours are nudged to AA on the theme surface and get a readable foreground', () => {
  for (const skin of A.SKINS) for (const hex of ['#ffff00', '#0000ff', '#808080', '#ff00ff', '#6366f1', '#14b8a6', '#f59e0b']) {
    const p = A.defaultPrefs(); p.theme.accent = hex; p.theme.mode = 'fixed'; p.theme.skin = skin.id;
    const r = A.resolveAccent(p, skin);
    assert.ok(A.contrast(r.accent, skin.surface) >= 4.5 - 0.01, `${skin.id} ${hex} -> ${r.accent}`);
    assert.ok(A.contrast(r.onAccent, r.accent) >= 4.5, `${skin.id} ${hex} on-accent`);
  }
  assert.equal(A.resolveAccent(A.defaultPrefs(), A.SKINS[0]), null);
});
test('navigation order keeps unknown pages at the end and moves one step at a time', () => {
  assert.deepEqual(A.orderNav(['a', 'b', 'c'], ['c', 'x', 'a']), ['c', 'a', 'b']);
  assert.deepEqual(A.orderNav(['a', 'b'], undefined), ['a', 'b']);
  assert.deepEqual(A.moveItem(['a', 'b', 'c'], 'c', -1), ['a', 'c', 'b']); assert.deepEqual(A.moveItem(['a', 'b'], 'a', -1), ['a', 'b']);
});
test('presets combine layout, theme and font and always validate', () => {
  assert.deepEqual(A.PRESETS.map(p => p.id), ['studio', 'terminal', 'minimal', 'kiosk', 'paper', 'el-capitane']);
  for (const preset of A.PRESETS) {
    const p = A.applyPreset(A.defaultPrefs(), preset.id);
    assert.deepEqual(A.sanitizePrefs(p), p); assert.notDeepEqual(p.layout, A.defaultPrefs().layout);
  }
  const kiosk = A.applyPreset(A.defaultPrefs(), 'kiosk');
  assert.equal(kiosk.layout.shell, 'kiosk'); assert.equal(kiosk.theme.skin, 'oled'); assert.equal(kiosk.oled.shift, true); assert.equal(kiosk.oled.idleMin, 5);
  assert.equal(A.applyPreset(A.defaultPrefs(), 'nope').layout.shell, 'sidebar');
});
test('OLED pixel shift walks a small ring, one step a minute, and returns to the start', () => {
  const pts = Array.from({length: 8}, (_, m) => A.shiftOffset(m));
  assert.equal(new Set(pts.map(p => p.x + ',' + p.y)).size, 8);
  for (const p of pts) assert.ok(Math.abs(p.x) <= 3 && Math.abs(p.y) <= 3);
  assert.deepEqual(A.shiftOffset(8), pts[0]); assert.deepEqual(A.shiftOffset(-1), pts[7]); assert.deepEqual(A.shiftOffset(3.9), pts[3]);
  assert.deepEqual(A.shiftOffset(1, 6), {x: 4, y: 2}); assert.deepEqual(A.shiftOffset(1, 0), {x: 0, y: 0});
});
test('screensaver: 5 minutes in Kiosk, off elsewhere, and dimming comes first', () => {
  const p = A.defaultPrefs();
  assert.equal(A.idleMinutes(p), 0); assert.equal(A.idleStage(3600e3, p), 'active');
  p.layout.shell = 'kiosk';
  assert.equal(A.idleMinutes(p), 5); assert.equal(A.idleStage(299e3, p), 'active'); assert.equal(A.idleStage(300e3, p), 'saver');
  p.oled.dim = true;
  assert.equal(A.idleStage(30e3, p), 'active'); assert.equal(A.idleStage(60e3, p), 'dim'); assert.equal(A.idleStage(299e3, p), 'dim'); assert.equal(A.idleStage(300e3, p), 'saver');
  p.oled.idleMin = 1; assert.equal(A.idleStage(30e3, p), 'dim'); assert.equal(A.idleStage(60e3, p), 'saver');
  p.oled.idleMin = 0; assert.equal(A.idleStage(9e6, p), 'dim'); // explicit off beats the Kiosk default
  p.layout.shell = 'sidebar'; p.oled.idleMin = 2; assert.equal(A.idleStage(120e3, p), 'saver');
  p.oled.dim = false; assert.equal(A.idleStage(60e3, p), 'active');
});
test('the screensaver clock drifts to new spots inside the screen', () => {
  const seen = new Set();
  for (let i = 0; i < 40; i++) { const p = A.driftPosition(i); assert.ok(p.x >= 10 && p.x <= 90 && p.y >= 15 && p.y <= 85); seen.add(p.x + ',' + p.y); }
  assert.ok(seen.size > 30);
});
test('wake lock is wanted only in Kiosk, when enabled, and while visible', () => {
  const p = A.defaultPrefs(); p.oled.keepOn = true;
  assert.equal(A.wantsWakeLock(p, true), false); p.layout.shell = 'kiosk';
  assert.equal(A.wantsWakeLock(p, true), true); assert.equal(A.wantsWakeLock(p, false), false);
  p.oled.keepOn = false; assert.equal(A.wantsWakeLock(p, true), false);
});
test('units and clock format', () => {
  assert.match(A.formatTemp(40, 'f'), /104\.0/); assert.match(A.formatTemp(40, 'c'), /40\.0/);
  assert.equal(A.formatClock(new Date(2026, 0, 1, 15, 4), '24'), '15:04'); assert.equal(A.formatClock(new Date(2026, 0, 1, 15, 4), '12'), '3:04 PM');
  assert.equal(A.formatClock(new Date(2026, 0, 1, 0, 5, 9), '12', true), '12:05:09 AM');
});

// ---- Themes: every theme defines the whole token set and meets WCAG AA ----
const cssOf = id => { const m = new RegExp(`(?:^|[\\n,]\\s*)(?::root, )?\\[data-skin="${id}"\\] \\{ ([^}]*)\\}`).exec(html.split('</style>')[0]); return m && Object.fromEntries([...m[1].matchAll(/(--)?([\w-]+): ([^;]+);/g)].map(x => [x[2], x[3].trim()])); };
test('13 original themes, each with the full token set and matching preview colours', () => {
  assert.ok(A.SKINS.length >= 12); assert.equal(new Set(A.SKINS.map(s => s.id)).size, A.SKINS.length);
  for (const id of ['homedroid-dark', 'homedroid-light', 'oled', 'midnight', 'forest', 'ember', 'nordic', 'paper', 'solar', 'contrast-dark', 'contrast-light', 'terminal', 'lavender', 'el-capitane', 'el-capitane-dark']) assert.ok(A.SKINS.some(s => s.id === id), id);
  for (const s of A.SKINS) {
    const t = cssOf(s.id); assert.ok(t, 'css for ' + s.id);
    for (const k of ['bg', 'surface', 'surface-2', 'line', 'line-2', 'text', 'text-2', 'muted', 'accent', 'on-accent', 'ok', 'warn', 'bad', 'on-danger', 'code', 'term-bg', 'term-fg', 'color-scheme']) assert.ok(t[k], `${s.id} --${k}`);
    assert.equal(t['color-scheme'], s.dark ? 'dark' : 'light');
    assert.deepEqual([t.bg, t.surface, t.text, t.accent], [s.bg, s.surface, s.text, s.accent], s.id + ' preview colours');
  }
  assert.equal(A.SKINS.filter(s => s.dark).length >= 7 && A.SKINS.filter(s => !s.dark).length >= 5, true);
});
test('every theme passes WCAG AA for text, accents, status colours, borders and the terminal', () => {
  for (const s of A.SKINS) {
    const t = cssOf(s.id), fail = [], need = (label, a, b, min = 4.5) => { const c = A.contrast(a, b); if (c < min) fail.push(`${label} ${c.toFixed(2)}`); };
    const soft = (c, p) => A.mixHex(c, t.surface, p);
    for (const bg of [t.bg, t.surface, t['surface-2'], t.code]) { need('text', t.text, bg); need('text-2', t['text-2'], bg); need('muted', t.muted, bg); need('accent', t.accent, bg); }
    need('accent on accent-soft', t.accent, soft(t.accent, .14)); need('text on accent-soft', t.text, soft(t.accent, .14));
    need('on-accent', t['on-accent'], t.accent); need('on-accent hover', t['on-accent'], A.mixHex(t.accent, t.text, .8));
    for (const k of ['ok', 'warn', 'bad']) { need(k, t[k], t.surface); need(k + ' on soft', t[k], soft(t[k], .12)); need(k + ' on bg', t[k], t.bg); }
    need('on-danger', t['on-danger'], t.bad); need('line-2 on surface', t['line-2'], t.surface, 3); need('line-2 on bg', t['line-2'], t.bg, 3);
    need('terminal', t['term-fg'], t['term-bg']); const hover = A.mixHex(t.text, t.surface, .08); need('text on hover', t.text, hover); need('muted on hover', t.muted, hover);
    assert.deepEqual(fail, [], s.id);
  }
});

// ---- Fonts, layouts and structure ----
test('font choices, layouts and appearance attributes all have CSS behind them', () => {
  for (const f of A.FONT_UI.filter(x => !['system', 'custom'].includes(x))) assert.match(html, new RegExp(`html\\[data-font-ui="${f}"\\]`), f);
  for (const f of A.FONT_HEAD.filter(x => !['inherit', 'custom'].includes(x))) assert.match(html, new RegExp(`html\\[data-font-head="${f}"\\]`), f);
  assert.match(html, /html\[data-font-mono="system"\]/); assert.match(html, /JetBrainsMono-Regular\.woff2/);
  for (const l of ['rail', 'topbar', 'split', 'focus', 'kiosk']) assert.match(html, new RegExp(`html\\[data-layout="${l}"\\]`), l);
  for (const o of ['list', 'big', 'bento']) assert.match(html, new RegExp(`html\\[data-ov="${o}"\\]`), o);
  for (const [k, vals] of Object.entries({radius: ['sharp', 'pill'], density: ['compact', 'spacious'], shadow: ['flat', 'elevated'], bg: ['gradient', 'mesh', 'grain'], width: ['fixed', 'full']})) for (const v of vals) assert.match(html, new RegExp(`html\\[data-${k}="${v}"\\]`), k + v);
  assert.match(html, /--fs: var\(--fscale\)/);
  assert.doesNotMatch(html.split('</style>')[0], /url\(['"]?(?:https?:|data:|\/\/)/); // no external or data: assets: the CSP forbids them
});
test('navigation groups and reserved slots are in place for new pages', () => {
  const nav = html.match(/<nav class="nav"[\s\S]*?<\/nav>/)[0];
  assert.deepEqual([...nav.matchAll(/class="ng(?: solo)?" data-group="(\w+)"/g)].map(m => m[1]), ['dashboard', 'apps', 'data', 'network', 'devices', 'system']);
  for (const slot of ['Files', 'Tailscale', 'Desktop']) assert.ok(nav.includes(slot), 'slot ' + slot);
  assert.match(script, /How to add a page/); assert.match(html, /id="ovStats"/);
  for (const id of ['ovStats', 'ovSub']) assert.ok(html.includes(`id="${id}"`), id);
  assert.ok(!html.includes('id="ovGrid"') && !html.includes('id="ovHealth"') && !html.includes('id="ovReach"'), 'the widget grid is gone');
  assert.match(html, /id="customize"/); assert.match(html, /id="saver"/); assert.match(html, /id="inspector"/);
});

// ---- Phone sync: GET/PUT /api/ui/prefs, debounced, tolerant of older phones ----
function syncSetup({getStatus = 200, remote = {}, putStatus = 200} = {}) {
  const requests = [], timers = [], cache = {}, calls = {apply: 0, login: 0};
  const context = vm.createContext({URL, console, JSON, Date, Object,
    fetch: async (url, o) => {
      requests.push({url, method: o.method, headers: o.headers, body: o.body && JSON.parse(o.body)});
      const status = o.method === 'GET' ? getStatus : putStatus;
      return {status, ok: status < 400, json: async () => status >= 400 ? {error: 'nope'} : o.method === 'GET' ? remote : {...JSON.parse(o.body), updated: 5000}};
    },
    setTimeout: fn => timers.push(fn) && timers.length, clearTimeout() {}, store: (k, v) => { cache[k] = v; }, stored: k => cache[k] ?? null, authed: true,
    matchMedia: () => ({matches: false}), showLogin() { calls.login++; }, applyAppearance() { calls.apply++; }, renderDash() {}, drawCustomize() {}, $: () => ({open: false}), toast() {}, syncWakeLock() {}, document: {documentElement: {}, addEventListener() {}}});
  vm.runInContext(layout + script.slice(script.indexOf("const PREFS_KEY = 'hd.prefs';"), script.indexOf('// ---- Applying the look')), context);
  return {context, requests, timers, cache, calls, run: s => vm.runInContext(s, context)};
}
test('changes are saved with PUT, the request header and a debounce, and cached for the next load', async () => {
  const t = syncSetup();
  t.run("setPref('layout.shell', 'rail'); setPref('theme.radius', 'pill');");
  assert.equal(t.requests.length, 0); assert.equal(t.timers.length, 2); // one pending timer per change, only the last one runs
  assert.equal(JSON.parse(t.cache['hd.prefs']).layout.shell, 'rail');
  await t.timers.at(-1)();
  assert.equal(t.requests.length, 1);
  const r = t.requests[0];
  assert.equal(r.method, 'PUT'); assert.equal(r.url, '/api/ui/prefs'); assert.equal(r.headers['X-Homedroid-Request'], '1'); assert.equal(r.body.v, 1);
  assert.equal(r.body.layout.shell, 'rail'); assert.equal(r.body.theme.radius, 'pill');
  assert.equal(t.run('prefs.updated'), 5000); // the phone's timestamp wins
});
test('an older phone without the endpoint keeps working from the cache and is not asked again', async () => {
  const t = syncSetup({getStatus: 404, putStatus: 404});
  await t.run('syncPrefs()'); assert.equal(t.run('prefsRemote'), false);
  t.run("setPref('layout.shell', 'split')"); assert.equal(t.timers.length, 0); assert.equal(t.requests.length, 1);
  assert.equal(JSON.parse(t.cache['hd.prefs']).layout.shell, 'split');
});
test('after login newer prefs from the phone are adopted; older ones are replaced by ours', async () => {
  const newer = {v: 1, updated: 9e12, layout: {shell: 'topbar'}, theme: {mode: 'fixed', skin: 'forest'}};
  const t = syncSetup({remote: newer}); await t.run('syncPrefs()');
  assert.equal(t.run('prefs.layout.shell'), 'topbar'); assert.equal(t.run('prefs.theme.skin'), 'forest'); assert.equal(t.calls.apply, 1);
  const t2 = syncSetup({remote: {v: 1, updated: 5, layout: {shell: 'rail'}}}); t2.run("prefs.updated = 100; prefs.layout.shell = 'focus'");
  await t2.run('syncPrefs()'); assert.equal(t2.run('prefs.layout.shell'), 'focus'); assert.equal(t2.timers.length, 1); // queued to send ours
  const t3 = syncSetup({remote: {}}); await t3.run('syncPrefs()'); assert.equal(t3.timers.length, 0); // nothing customized, nothing to send
});
test('oversized prefs are not sent to the phone', async () => {
  const t = syncSetup();
  t.run("prefs = defaultPrefs(); prefs.nav.title = 'x'.repeat(300 * 1024);");
  assert.ok(t.run('prefsBytes(prefs)') > 256 * 1024);
  await t.run('pushPrefs()'); assert.equal(t.requests.length, 0);
});
