'use strict';
// wg-easy page: the nav entry and page wiring, the copy in all four languages, the draw function's
// three states (missing, running, installed but not running), the run script's real-root guard and
// the mock's generic install path for the catalog entry in apps.json. The phone's side is the
// catalog itself (oci driver).
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const slice = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
const copySection = slice('// ---- Dashboard copy', '// ---- End dashboard copy');
const pageCode = slice('// ---- wg-easy page', '// ---- End wgeasy');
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

test('the wg-easy page is wired into the dashboard', () => {
  assert.ok(pageCode.length > 1000);
  assert.match(html, /<a title="WireGuard" href="#wgeasy" data-tab="wgeasy">/);
  assert.match(html, /<section data-view="wgeasy" class="hidden">/);
  assert.ok(html.includes('id="wgeBody"'));
  assert.match(pageCode, /data-act="wgeasyInstall"/);
  assert.match(pageCode, /\bwgeasyInstall\s*\(/);
  assert.ok(html.includes("registerPage('wgeasy', renderWgeasy, 5000);"));
  // The nav entry sits in the Network & Access group, after Pi-hole.
  const nav = html.indexOf('data-group="network"');
  assert.ok(nav > 0 && html.indexOf('data-tab="pihole"', nav) < html.indexOf('data-tab="wgeasy"', nav));
  assert.ok(html.indexOf('data-tab="wgeasy"', nav) < html.indexOf('</nav>', nav), 'the entry is inside the nav');
  // The logo is registered so the card and the phone show the wg-easy mark.
  assert.match(html, /'vaultwarden', 'wgeasy', 'ytptube'/);
  // The direct link mirrors the nav entry.
  const direct = fs.readFileSync('app/src/main/java/dev/homedroid/DirectLinksCore.kt', 'utf8');
  assert.match(direct, /"pihole", "wgeasy"/);
});

test('every phrase the page shows has a row in all four languages', () => {
  const found = new Set(), add = s => found.add(s.replace(/\s+/g, ' ').trim());
  for (const m of pageCode.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  // Static copy: the heading blurb. "wg-easy", "WireGuard" and "UDP" are product/protocol names and stay untranslated.
  for (const s of ['Your own VPN hub: join your devices into a private LAN, managed from a web interface.']) add(s);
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
  // The page's own card copy lives in localizedModules like every other catalog module.
  const local = slice('const localizedModules = {', 'const APP_LOGIN_COPY');
  assert.ok(local.includes('wgeasy: {'), 'localizedModules has a wgeasy entry');
  for (const lang of ['en', "'pt-BR'", 'ar', 'ru']) {
    const block = local.slice(local.indexOf('wgeasy: {'));
    assert.ok(block.includes(`${lang}: {description:`), `wgeasy copy for ${lang}`);
  }
});

// ---- the draw function ----------------------------------------------------------------------------

/** Runs the page slice and draws one module state, returning the HTML written to #wgeBody. */
function draw(x) {
  let written = null;
  const ctx = vm.createContext({
    $: () => ({}), setHTML: (_el, h) => { written = h; },
    t: s => s, esc, icon: name => `<svg class="i"><use href="#i-${name}"/></svg>`,
    appUrl: port => `http://phone.local:${port}`,
    api: async () => ({apps: x ? [x] : []}),
    registerPage: () => {}, ACT: {},
  });
  vm.runInContext(`${pageCode}\nthis.draw = drawWgeasy;`, ctx);
  ctx.draw(x || null);
  return written;
}

test('without the module the page offers the install', () => {
  const h = draw(null);
  assert.match(h, /wg-easy is not installed yet\. Install it to run your own WireGuard VPN on this phone\./);
  assert.match(h, /data-act="wgeasyInstall"[^>]*>.*Install wg-easy/);
  assert.match(h, /UI 8097 · VPN UDP 51820/);
  assert.doesNotMatch(h, /Open wg-easy/);
});

test('a running module shows the link to its web UI', () => {
  const h = draw({id: 'wgeasy', installed: true, enabled: true, state: 'running', port: 8097});
  assert.match(h, /href="http:\/\/phone\.local:8097\/"[^>]*target="_blank"/);
  assert.match(h, /Open wg-easy/);
  assert.match(h, /Running/);
  assert.match(h, /The first time you open it, the setup wizard creates the admin account and the VPN network\./);
  assert.match(h, /The VPN tunnel needs the chroot root feature/);
  assert.match(h, /UDP port 51820/);
  assert.doesNotMatch(h, /not installed yet/);
});

test('an installed but not running module points at the root feature and the logs', () => {
  const h = draw({id: 'wgeasy', installed: true, enabled: true, state: 'error', port: 8097});
  assert.match(h, /wg-easy is installed but not running\. The tunnel needs the chroot root feature; check its logs on the Services page\./);
  assert.doesNotMatch(h, /Open wg-easy/);
  assert.doesNotMatch(h, /Install wg-easy/);
});

// ---- the catalog entry ----------------------------------------------------------------------------

test('the run script stops with a clear message unless it runs as real root', () => {
  const catalog = JSON.parse(fs.readFileSync('app/src/main/assets/apps.json', 'utf8'));
  const w = catalog.find(a => a.id === 'wgeasy');
  assert.equal(w.port, 8097);
  assert.equal(w.update.kind, 'oci');
  assert.equal(w.images.server, 'ghcr.io/wg-easy/wg-easy:15.5.0');
  assert.equal(w.setupNotice, true, 'the first-run wizard notice is declared');
  // The tunnel needs real root: Services never starts this module under proot (it would only
  // fail in a restart loop); without the chroot feature it stays stopped and the log says why.
  assert.equal(w.requiresChroot, true, 'the module declares that it needs the chroot root feature');
  const svc = w.services.find(s => s.name === 'server');
  assert.deepEqual(svc.binds, [['@data/wgeasy', '/etc/wireguard']]);
  assert.equal(svc.env.INSECURE, 'true', 'the UI must stay on plain http for the Open button');
  assert.equal(svc.env.DISABLE_IPV6, 'true', 'the tunnel conf must not need ip6tables');
  const run = svc.run.join(' ');
  // wg-quick needs a real kernel interface: CapEff is zero for every unprivileged process,
  // including proot's fake root, so the guard tells the user about the chroot root feature.
  assert.match(run, /CapEff/);
  assert.match(run, /chroot root feature/);
  // Clients are DNS-only by default: nothing is forwarded between wg0 and the WAN, so the run
  // script must not switch IP forwarding on (hotspot routing owns that switch for its clients).
  assert.doesNotMatch(run, /ip_forward/);
  assert.match(run, /exec \/usr\/bin\/dumb-init node server\/index\.mjs/);
  // The unattended-setup env applies wg-easy's first-start defaults: every new client gets a
  // DNS-only AllowedIP (the phone's VPN address, so no internet transit) and the phone itself
  // as its DNS server (Pi-hole binds the real 53 under the chroot feature).
  assert.equal(svc.env.INIT_ENABLED, 'true', 'the first-start defaults are applied unattended');
  assert.equal(svc.env.INIT_DNS, '10.8.0.1', 'new clients resolve names through the phone');
  assert.equal(svc.env.INIT_ALLOWED_IPS, '10.8.0.1/32', 'new clients route only to the phone, not the internet');
});

// ---- the mock's generic install path ---------------------------------------------------------------

test('the mock lists wg-easy from the catalog and installs it like any module', async t => {
  const {request} = await fixture(t);
  let {status, data} = await request('modules');
  assert.equal(status, 200);
  let w = data.apps.find(a => a.id === 'wgeasy');
  assert.ok(w, 'wg-easy is in the catalog');
  assert.equal(w.port, 8097);
  assert.equal(w.openable, true);
  assert.equal(w.installed, false);
  assert.equal(w.setupNotice, false, 'the notice only shows once installed');
  let r = await request('modules/wgeasy/install', 'POST');
  assert.equal(r.status, 200);
  // The job finishes asynchronously and the daemon starts as "starting"; poll until it runs.
  for (let i = 0; i < 400 && !(w.installed && w.state === 'running'); i++) {
    await new Promise(resolve => setTimeout(resolve, 10));
    w = (await request('modules')).data.apps.find(a => a.id === 'wgeasy');
  }
  assert.equal(w.installed, true);
  assert.equal(w.enabled, true);
  assert.equal(w.state, 'running');
  assert.equal(w.setupNotice, true, 'after installing, the card offers the finish-setup notice');
});