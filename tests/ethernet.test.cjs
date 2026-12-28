'use strict';
// Ethernet page: the mock endpoint's rules, the page wired into the dashboard and its copy in all
// four languages. The phone's side (ip parsing, credentials, root scripts) is EthernetCoreTest.kt.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const slice = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
const copySection = slice('// ---- Dashboard copy', '// ---- End dashboard copy');
const pageCode = slice('// ---- Ethernet page', '// ---- End ethernet');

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

test('the Ethernet page is wired into the dashboard', () => {
  assert.ok(pageCode.length > 1000);
  assert.match(html, /<a title="Ethernet" href="#ethernet" data-tab="ethernet">/);
  assert.match(html, /<section data-view="ethernet" class="hidden">/);
  for (const id of ['ethLinks', 'ethPppoeNotice', 'ethPrereq', 'ethSession', 'ethPppoeForm', 'ethUser', 'ethPass', 'ethAuto', 'ethConnectBtn', 'ethDisconnectBtn', 'ethPppoeMessage']) {
    assert.ok(html.includes(`id="${id}"`), id);
  }
  for (const act of ['ethRefresh', 'ethPppoeSave', 'ethPppoeConnect', 'ethPppoeDisconnect']) {
    assert.ok(html.includes(`data-act="${act}"`), act);
    assert.match(pageCode, new RegExp(`\\b${act}\\b`), act);
  }
  assert.ok(html.includes("registerPage('ethernet', renderEthernet, 5000);"));
  // The nav entry sits in the Network & Access group, between Hotspot and Tailscale.
  const nav = html.indexOf('data-group="network"');
  assert.ok(html.indexOf('data-tab="hotspot"', nav) < html.indexOf('data-tab="ethernet"', nav) && html.indexOf('data-tab="ethernet"', nav) < html.indexOf('data-tab="tailscale"', nav));
});

test('every phrase the page shows has a row in all four languages', () => {
  const found = new Set(), add = s => found.add(s.replace(/\s+/g, ' ').trim());
  for (const m of pageCode.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  // Static copy: the heading, the blurb and the form labels/placeholders.
  for (const s of ['Ethernet', 'Wired connection and PPPoE login for a USB Ethernet adapter.', 'PPPoE login', 'Username', 'Leave blank to keep the saved password', 'Reconnect automatically when the server starts or the link drops', 'Refresh', 'Save', 'Connect', 'Disconnect']) add(s);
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

// ---- mock endpoint -------------------------------------------------------------------------------

/** The mock's root manager grants at once, so enabling root is all a test needs. */
async function rootOn(request, on = true) {
  const r = await request('root', 'POST', {enabled: on});
  assert.equal(r.status, 200);
}

test('GET /api/ethernet reports the adapter; the PPPoE part waits for root', async t => {
  const {request} = await fixture(t);
  let {status, data} = await request('ethernet');
  assert.equal(status, 200);
  const eth = data.interfaces.find(i => i.name === 'eth0');
  assert.ok(eth && eth.up && eth.carrier && eth.address && eth.default, 'eth0 is the wired default');
  assert.ok(!data.interfaces.some(i => i.name === 'lo'), 'loopback is not listed');
  assert.deepEqual(data.default, {iface: 'eth0', gateway: '192.168.1.1'});
  assert.equal(data.pppoe, null, 'without root there is no PPPoE state');
  await rootOn(request);
  data = (await request('ethernet')).data;
  const p = data.pppoe;
  assert.ok(p && p.rootReady && p.pppd && p.plugin && p.devPpp, 'the engine is ready on this phone');
  assert.equal(p.configured, false);
  assert.equal(p.session.up, false);
});

test('credentials are saved, validated and never echoed back as a password', async t => {
  const {request} = await fixture(t);
  await rootOn(request);
  let r = await request('ethernet', 'POST', {user: 'me@isp.example', pass: 's3cret', autoReconnect: true});
  assert.equal(r.status, 200);
  assert.equal(r.data.pppoe.user, 'me@isp.example');
  assert.equal(r.data.pppoe.configured, true);
  assert.equal(r.data.pppoe.autoReconnect, true);
  assert.ok(!('pass' in r.data.pppoe) && !JSON.stringify(r.data).includes('s3cret'), 'the password never leaves the phone');
  r = await request('ethernet', 'POST', {user: 'has space'});
  assert.equal(r.status, 400);
  assert.match(r.data.error, /character this phone cannot use/);
  r = await request('ethernet', 'POST', {pass: 'quo"te'});
  assert.equal(r.status, 400);
  r = await request('ethernet', 'POST', {user: ''});
  assert.equal(r.status, 200);
  assert.equal(r.data.pppoe.configured, false, 'an empty username clears it');
});

test('connect brings ppp0 up as the default route; disconnect brings it down', async t => {
  const {request} = await fixture(t);
  await rootOn(request);
  let r = await request('ethernet', 'POST', {connect: true});
  assert.equal(r.status, 400);
  assert.match(r.data.error, /username first/);
  await request('ethernet', 'POST', {user: 'me@isp.example', pass: 's3cret'});
  r = await request('ethernet', 'POST', {connect: true});
  assert.equal(r.status, 200);
  r = await request('ethernet');
  assert.equal(r.data.pppoe.session.up, true);
  assert.equal(r.data.pppoe.session.address, '100.64.12.34/32');
  assert.equal(r.data.default.iface, 'ppp0', 'the session becomes the way out');
  const ppp = r.data.interfaces.find(i => i.name === 'ppp0');
  assert.ok(ppp && ppp.default, 'ppp0 shows in the list as the default');
  r = await request('ethernet', 'POST', {disconnect: true});
  assert.equal(r.status, 200);
  r = await request('ethernet');
  assert.equal(r.data.pppoe.session.up, false);
  assert.equal(r.data.default.iface, 'eth0');
});

test('without root the PPPoE actions refuse', async t => {
  const {request} = await fixture(t);
  await rootOn(request);
  await request('ethernet', 'POST', {user: 'me@isp.example', pass: 's3cret'});
  await rootOn(request, false);
  let r = await request('ethernet', 'POST', {connect: true});
  assert.equal(r.status, 409);
  assert.match(r.data.error, /root features/);
  r = await request('ethernet', 'POST', {disconnect: true});
  assert.equal(r.status, 409);
  r = await request('ethernet');
  assert.equal(r.data.pppoe, null, 'the PPPoE state disappears with root');
});
