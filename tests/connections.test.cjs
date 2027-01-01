'use strict';
// The Connections page (Network & Access): one row per installed app that can be reached — its
// address chip, its Open button, and its logins behind a show/hide toggle. The app cards dropped
// the Open button, the port chip and the two Connection buttons when this page took them over;
// the card side is asserted in dashboard-redesign.test.cjs.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
const script = html.split('<script>')[1].split('</script>')[0];
const PAGE = script.slice(script.indexOf('// ---- Connections'), script.indexOf('// ---- End connections'));
const REVEAL = script.slice(script.indexOf('  async connReveal(b) {'), script.indexOf('\n  },', script.indexOf('  async connReveal(b) {')) + 4);
const COPY = {en: {user: 'Username', password: 'Default password', failed: 'Connection details are unavailable'}};

function makeCtx(mods, api = async () => ({})) {
  const calls = [], toasts = [], htmlCalls = new Map(), pages = [];
  const ctx = vm.createContext({
    esc: s => String(s ?? '').replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c])),
    icon: name => `<i-${name}/>`,
    badge: st => `<badge>${st}</badge>`,
    t: s => s,
    node: null,
    api: async path => { calls.push(path); return path === 'modules' ? mods : api(path); },
    setHTML: (el, markup) => { htmlCalls.set(el, markup); },
    $: sel => sel,
    registerPage: (id, fn, ms) => { pages.push([id, ms]); },
    refresh: () => { calls.push('refresh'); },
    toast: m => toasts.push(m),
    moduleConnectionCopy: COPY,
    moduleConnectionLocale: () => 'en',
    localizedModules: {},
    localizeModuleNotice: x => x.notice ? {text: x.notice, locale: null} : null,
    moduleAvatar: id => `<avatar>${id}</avatar>`,
    appUrl: p => `http://host:${p}`,
  });
  vm.runInContext(`${PAGE}\nthis.page = {renderConnections, connShown, connCache, getConnList: () => connList};`, ctx);
  vm.runInContext(`const ACT = {${REVEAL}}; this.ACT = ACT;`, ctx);
  return {calls, toasts, htmlCalls, pages, page: ctx.page, ACT: ctx.ACT};
}

const reachable = [
  {id: 'jellyfin', name: 'Jellyfin', installed: true, enabled: true, state: 'running', port: 8096, openable: true},
  {id: 'aria2', name: 'aria2', installed: true, enabled: true, state: 'running', port: 6800, openable: false},
  {id: 'adguard', name: 'AdGuard Home', installed: true, enabled: true, state: 'running', port: 3000, openable: true,
    notice: 'Web UI login: admin / ••••••', hasLoginNotice: true},
  {id: 'off-app', name: 'Off app', installed: true, enabled: false, state: 'stopped', port: 9000, openable: true},
  {id: 'no-port', name: 'No port app', installed: true, enabled: true, state: 'running', hasConnection: true},
];

test('the page lists reachable apps with their address, Open button and a login reveal', async () => {
  const h = makeCtx({core: [{id: 'tailscale', name: 'Tailscale', installed: true, port: 0}], apps: [...reachable,
    {id: 'gone', name: 'Gone', installed: false, port: 1234}]});
  await h.page.renderConnections();
  assert.deepEqual(h.pages, [['connections', 5000]], 'the page polls like the Service Manager');
  const out = h.htmlCalls.get('#cnList');
  // Tailscale keeps its own page; uninstalled apps and apps with nothing to reach stay out.
  assert.doesNotMatch(out, /Tailscale/);
  assert.doesNotMatch(out, /Gone/);
  for (const m of reachable) assert.match(out, new RegExp(m.name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')));
  // The address chip carries the full URL; Open only for a running, openable app.
  assert.match(out, /http:\/\/host:8096/);
  assert.match(out, /http:\/\/host:6800/);
  assert.equal((out.match(/>Open</g) || []).length, 2, 'only running, openable apps get Open');
  const rows = Object.fromEntries(out.split('<div class="card pad" data-mod="').slice(1)
    .map(r => [r.slice(0, r.indexOf('"')), r]));
  assert.doesNotMatch(rows['aria2'], /target="_blank"/, 'openable: false keeps the Open button away');
  assert.doesNotMatch(rows['off-app'], /target="_blank"/, 'a stopped app has nothing to open');
  assert.match(rows['jellyfin'], /target="_blank"/);
  assert.match(out, /<span class="badge">off<\/span>/);
  // The masked login notice shows while hidden; the real text never does before a reveal.
  assert.match(out, /Web UI login: admin/);
  assert.equal((out.match(/Show login details/g) || []).length, 2, 'the two rows that carry credentials');
  assert.doesNotMatch(out, /Username/);
});

test('connReveal fetches the login and the notice on demand, keeps them across refreshes, and hides them again', async () => {
  const h = makeCtx({core: [], apps: [reachable[2], reachable[4]]}, path =>
    path.endsWith('/notice') ? {notice: 'Web UI login: admin / s3cret-pw'} : {port: 3000, username: 'admin', password: '<secret>'});
  await h.page.renderConnections();
  // AdGuard: the notice endpoint answers and replaces the masked text; the login block stays empty.
  await h.ACT.connReveal({dataset: {id: 'adguard'}});
  assert.deepEqual(h.calls.filter(c => c.startsWith('modules/')), ['modules/adguard/notice']);
  assert.ok(h.calls.includes('refresh'), 'the action re-renders the page');
  await h.page.renderConnections();
  let out = h.htmlCalls.get('#cnList');
  assert.match(out, /s3cret-pw/);
  assert.doesNotMatch(out, /••••••/, 'the masked placeholder gives way to the real notice');
  assert.match(out, /Hide login details/);
  // Mosquitto-style: connection-only rows fetch /connection and show the credentials.
  await h.ACT.connReveal({dataset: {id: 'no-port'}});
  assert.deepEqual(h.calls.filter(c => c.startsWith('modules/')), ['modules/adguard/notice', 'modules/no-port/connection']);
  await h.page.renderConnections();
  out = h.htmlCalls.get('#cnList');
  assert.match(out, /Username<\/span><span class="mono" translate="no">admin/);
  assert.match(out, /&lt;secret&gt;/, 'the password is escaped like any other value');
  // Toggling AdGuard again hides its notice and brings the masked text back; the other row's
  // reveal is independent and stays open.
  await h.ACT.connReveal({dataset: {id: 'adguard'}});
  await h.page.renderConnections();
  out = h.htmlCalls.get('#cnList');
  const rows = Object.fromEntries(out.split('<div class="card pad" data-mod="').slice(1)
    .map(r => [r.slice(0, r.indexOf('"')), r]));
  assert.doesNotMatch(rows['adguard'], /s3cret-pw/);
  assert.match(rows['adguard'], /••••••/);
  assert.match(rows['adguard'], /Show login details/);
  assert.match(rows['no-port'], /&lt;secret&gt;/);
});

test('a reveal whose endpoints both fail toasts instead of opening an empty block', async () => {
  const h = makeCtx({core: [], apps: [reachable[2]]}, path => {
    if (path === 'modules') return {core: [], apps: [reachable[2]]};
    throw new Error('gone');
  });
  await h.page.renderConnections();
  await h.ACT.connReveal({dataset: {id: 'adguard'}});
  assert.deepEqual(h.toasts, ['Connection details are unavailable']);
  assert.ok(!h.page.connShown.has('null|adguard'), 'nothing stays revealed after a failure');
});

test('with nothing installed the page explains itself instead of listing an empty grid', async () => {
  const h = makeCtx({core: [], apps: []});
  await h.page.renderConnections();
  assert.match(h.htmlCalls.get('#cnList'), /Nothing to connect to yet — install an app and its address and logins appear here\./);
});
