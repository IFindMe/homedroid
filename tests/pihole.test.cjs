'use strict';
// Pi-hole page: the nav entry and page wiring, the copy in all four languages, the draw function's
// three states (missing, running, installed but not running) and the mock's generic install path
// for the catalog entry in apps.json. The phone's side is the catalog itself (stamp driver).
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const slice = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
const copySection = slice('// ---- Dashboard copy', '// ---- End dashboard copy');
const pageCode = slice('// ---- Pi-hole page', '// ---- End pihole');
const esc = s => String(s ?? '').replace(/[&<>"']/g, ch => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[ch]));

async function fixture(t) {
  const server = createMockServer({log() {}, delayMs: 1, jobStepMs: 1});
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  t.after(() => { server.closeAllConnections(); server.close(); });
  const request = async (route, method = 'GET', body) => {
    const res = await fetch(base + '/api/' + route, {method, headers: {Authorization: 'Bearer demo', ...(body === undefined ? {} : {'Content-Type': 'application/json'})}, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: res.status, data: await res.json()};
  };
  return {request};
}

// ---- wiring and copy ----------------------------------------------------------------------------

test('the Pi-hole page is wired into the dashboard', () => {
  assert.ok(pageCode.length > 1000);
  assert.match(html, /<a title="Pi-hole" href="#pihole" data-tab="pihole">/);
  assert.match(html, /<section data-view="pihole" class="hidden">/);
  assert.ok(html.includes('id="pihBody"'));
  assert.match(pageCode, /data-act="piholeInstall"/);
  assert.match(pageCode, /\bpiholeInstall\s*\(/);
  assert.ok(html.includes("registerPage('pihole', renderPihole, 5000);"));
  // The nav entry sits in the Network & Access group, after Tailscale.
  const nav = html.indexOf('data-group="network"');
  assert.ok(nav > 0 && html.indexOf('data-tab="tailscale"', nav) < html.indexOf('data-tab="pihole"', nav));
  assert.ok(html.indexOf('data-tab="pihole"', nav) < html.indexOf('</nav>', nav), 'the entry is inside the nav');
  // The logo is registered so the card and the phone show the Pi-hole mark.
  assert.match(html, /'opentubex-sync', 'pihole', 'prowlarr'/);
});

test('every phrase the page shows has a row in all four languages', () => {
  const found = new Set(), add = s => found.add(s.replace(/\s+/g, ' ').trim());
  for (const m of pageCode.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  // Static copy: the heading blurb. "Pi-hole" itself is a product name and stays untranslated.
  for (const s of ['Your own DNS server: block ads and trackers for every device on your network.']) add(s);
  const ctx = vm.createContext({navigator: {language: 'en'}, localStorage: {getItem: () => null}, MutationObserver: class { observe() {} takeRecords() { return []; } }, Intl,
    document: {documentElement: {lang: 'en', dir: 'ltr'}, body: {nodeType: 1, matches: () => false, closest: () => null, getAttribute: () => null, childNodes: [], firstElementChild: null}, title: 'Homedroid'}});
  vm.runInContext(`${copySection}\nthis.rows = DASH_ROWS;`, ctx);
  const keys = new Set(ctx.rows.map(r => r[0]));
  for (const phrase of found) {
    assert.ok(keys.has(phrase), `missing catalogue row: ${phrase}`);
    const row = ctx.rows.find(r => r[0] === phrase);
    assert.equal(row.length, 4, phrase); // English + pt-BR + ar + ru
    for (const cell of row.slice(1)) assert.ok(cell && String(cell).trim(), `${phrase}: empty translation`);
  }
});

// ---- the draw function ----------------------------------------------------------------------------

/** Runs the page slice and draws one module state, returning the HTML written to #pihBody. */
function draw(x) {
  let written = null;
  const ctx = vm.createContext({
    $: () => ({}), setHTML: (_el, h) => { written = h; },
    t: s => s, esc, icon: name => `<svg class="i"><use href="#i-${name}"/></svg>`,
    appUrl: port => `http://phone.local:${port}`,
    api: async () => ({apps: x ? [x] : []}),
    registerPage: () => {}, ACT: {},
  });
  vm.runInContext(`${pageCode}\nthis.draw = drawPihole;`, ctx);
  ctx.draw(x || null);
  return written;
}

test('without the module the page offers the install', () => {
  const h = draw(null);
  assert.match(h, /Pi-hole is not installed yet\. Install it to run your own DNS server on this phone\./);
  assert.match(h, /data-act="piholeInstall"[^>]*>.*Install Pi-hole/);
  assert.doesNotMatch(h, /Open Pi-hole/);
});

test('a running module shows the link to its login page', () => {
  const h = draw({id: 'pihole', installed: true, enabled: true, state: 'running', port: 8082});
  assert.match(h, /href="http:\/\/phone\.local:8082\/admin\/"[^>]*target="_blank"/);
  assert.match(h, /Open Pi-hole/);
  assert.match(h, /Running/);
  assert.match(h, /The first time you open it, Pi-hole asks you to set the admin password\./);
  assert.match(h, /DNS listens on port 53 with the chroot root feature/);
  assert.doesNotMatch(h, /not installed yet/);
});

test('an installed but stopped module says how to start it', () => {
  const h = draw({id: 'pihole', installed: true, enabled: false, state: 'stopped', port: 8082});
  assert.match(h, /Pi-hole is installed but not running\. Enable it on the Services page\./);
  assert.doesNotMatch(h, /Open Pi-hole/);
  assert.doesNotMatch(h, /Install Pi-hole/);
});

test('the running card shows the DNS port the daemon actually listens on', () => {
  assert.match(draw({id: 'pihole', installed: true, enabled: true, state: 'running', port: 8082, runtime: 'proot'}), /DNS 1053 ·/);
  assert.match(draw({id: 'pihole', installed: true, enabled: true, state: 'running', port: 8082, runtime: 'chroot'}), /DNS 53 ·/);
});

// ---- the mock's generic install path ---------------------------------------------------------------

test('the run script moves DNS to 53 only as real root and keeps user-chosen ports', () => {
  const catalog = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'));
  const run = catalog.find(a => a.id === 'pihole').run.join(' ');
  // proot cannot bind below 1024, so 1053 stays; the chroot root feature runs as real root,
  // which CapEff (zero for every unprivileged process) tells apart. Only 53 and 1053 switch.
  assert.match(run, /CapEff/);
  assert.match(run, /want=53/);
  assert.match(run, /want=1053/);
  assert.match(run, /53\|1053\)/);
  assert.match(run, /exec \/usr\/local\/bin\/pihole-FTL -f/);
});

test('the mock lists Pi-hole from the catalog and installs it like any module', async t => {
  const {request} = await fixture(t);
  let {status, data} = await request('modules');
  assert.equal(status, 200);
  let pihole = data.apps.find(a => a.id === 'pihole');
  assert.ok(pihole, 'Pi-hole is in the catalog');
  assert.equal(pihole.port, 8082);
  assert.equal(pihole.openable, true);
  assert.equal(pihole.installed, false);
  let r = await request('modules/pihole/install', 'POST');
  assert.equal(r.status, 200);
  // The job finishes asynchronously and the daemon starts as "starting"; poll until it runs.
  for (let i = 0; i < 400 && !(pihole.installed && pihole.state === 'running'); i++) {
    await new Promise(resolve => setTimeout(resolve, 10));
    pihole = (await request('modules')).data.apps.find(a => a.id === 'pihole');
  }
  assert.equal(pihole.installed, true);
  assert.equal(pihole.enabled, true);
  assert.equal(pihole.state, 'running');
});
