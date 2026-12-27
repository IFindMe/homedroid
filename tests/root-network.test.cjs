'use strict';
// Root feature "repeater-routing" (Hotspot without a proxy): the dashboard block and the mock.
// The phone's side (rules, scripts, parsing of ip rule/route) is covered by RootRepeaterRoutingCoreTest.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const {rootPage, STATUS, COPY} = require('./root-dashboard.test.cjs');

const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const LOCALES = ['en', 'pt-BR', 'ar', 'ru'];
const IDS = ['repeater-routing'];
const placeholders = text => [...String(text).matchAll(/\{(\w+)\}/g)].map(m => m[1]).sort().join(',');
const plain = x => JSON.parse(JSON.stringify(x));

/** The page with the status of the two features set by [over] (feature id -> {enabled, settings, status}). */
function withFeatures(over) {
  const s = STATUS();
  for (const [id, v] of Object.entries(over)) s.features[id] = {enabled: false, settings: {}, status: {}, last: null, ...v};
  return s;
}
async function draw(language, over) {
  const p = rootPage(language, {status: withFeatures(over)});
  await p.P.renderRoot();
  return p;
}
const card = (p, id) => {
  const h = p.nodes['#rtFeatures'].innerHTML, at = h.indexOf(`data-root-feature="${id}"`);
  return h.slice(at, h.indexOf('data-root-feature=', at + 10) > 0 ? h.indexOf('data-root-feature=', at + 10) : undefined);
};

test('the blocks are present and their catalogues match in every locale', async () => {
  for (const id of IDS) {
    const a = html.indexOf(`// ---- Root feature: ${id} ----`), b = html.indexOf(`// ---- End root feature: ${id} ----`);
    assert.ok(a > 0 && b > a, id);
    const p = rootPage('en'), ui = p.P.ROOT_UI[id];
    assert.ok(ui && typeof ui.body === 'function', id);
    assert.deepEqual(Object.keys(ui.copy), LOCALES, id);
    const en = ui.copy.en;
    for (const loc of LOCALES.slice(1)) {
      assert.deepEqual(Object.keys(ui.copy[loc]), Object.keys(en), `${id} ${loc} keys`);
      for (const k of Object.keys(en)) {
        assert.ok(ui.copy[loc][k].trim().length > 0, `${id} ${loc}.${k}`);
        assert.equal(placeholders(ui.copy[loc][k]), placeholders(en[k]), `${id} ${loc}.${k} placeholders`);
      }
    }
  }
});


test('repeater-routing: shows waiting, routing and no-network states and says devices just join', async () => {
  const waiting = await draw('en', {'repeater-routing': {enabled: true, status: {state: 'waiting'}}});
  assert.ok(card(waiting, 'repeater-routing').includes('Waiting for the hotspot'));
  const routing = await draw('en', {'repeater-routing': {enabled: true, status: {state: 'routing', group: 'p2p-wlan0-0', address: '192.168.49.1', upstream: 'wlan0', dns: '192.168.1.1'}}});
  const h = card(routing, 'repeater-routing');
  assert.ok(h.includes('<bdi dir="ltr" translate="no">p2p-wlan0-0</bdi> → <bdi dir="ltr" translate="no">wlan0</bdi>'));
  assert.ok(h.includes('192.168.1.1')); assert.ok(h.includes('the phone routes their traffic'));
  const none = await draw('en', {'repeater-routing': {enabled: true, status: {state: 'no_upstream'}}});
  assert.match(card(none, 'repeater-routing'), /class="notice warn"/);
  const off = await draw('en', {'repeater-routing': {enabled: false, status: {state: 'waiting'}}});
  assert.ok(!card(off, 'repeater-routing').includes('Waiting for the repeater'));
  const mobile = await draw('en', {'repeater-routing': {enabled: true, status: {state: 'routing', group: 'p2p0', upstream: 'rmnet1', dns: null}}});
  assert.ok(card(mobile, 'repeater-routing').includes('rmnet1'));
});

test('repeater-routing: interface names from the phone are escaped', async () => {
  const p = await draw('en', {'repeater-routing': {enabled: true, status: {state: 'routing', group: '<img src=x>', upstream: 'wlan0', dns: null}}});
  assert.ok(!card(p, 'repeater-routing').includes('<img'));
});

test('both blocks render in every locale (right to left in Arabic) without raw placeholders', async () => {
  const over = {ports: {enabled: true, settings: {}, status: {mappings: [{proto: 'tcp', from: 80, to: 8080}], skipped: [{key: 'dns', reason: 'dns_off'}], applied: true, https: true}},
    'repeater-routing': {enabled: true, status: {state: 'routing', group: 'p2p0', upstream: 'wlan0', dns: '10.0.0.1'}}};
  for (const language of ['en-US', 'pt-BR', 'ar-SA', 'ru-RU']) {
    const p = await draw(language, over);
    for (const id of IDS) assert.doesNotMatch(card(p, id), /\{(from|to|proto|group|upstream|dns)\}/, `${language} ${id}`);
    assert.equal(p.nodes['section[data-view="root"]'].dir, language.startsWith('ar') ? 'rtl' : 'ltr');
  }
});

async function mock(t) {
  const server = createMockServer({log() {}, delayMs: 5, jobStepMs: 1});
  await new Promise(r => server.listen(0, '127.0.0.1', r)); t.after(() => { server.closeAllConnections(); server.close(); });
  const base = `http://127.0.0.1:${server.address().port}`;
  return async (route, method = 'GET', body) => {
    const res = await fetch(base + '/api/' + route, {method, headers: {Authorization: 'Bearer demo', ...(body === undefined ? {} : {'Content-Type': 'application/json'})}, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: res.status, data: await res.json().catch(() => null)};
  };
}


test('mock repeater-routing: waiting until on, then routing; the mock-only action shows other states', async t => {
  const r = await mock(t);
  await r('root', 'POST', {enabled: true});
  assert.equal((await r('root')).data.features['repeater-routing'].status.state, 'waiting');
  const on = (await r('root/repeater-routing', 'POST', {enabled: true})).data.features['repeater-routing'];
  assert.equal(on.status.state, 'routing'); assert.equal(on.status.upstream, 'wlan0'); assert.equal(on.status.group, 'p2p-wlan0-0');
  const none = await r('root/repeater-routing/_mock', 'POST', {state: 'no_upstream'});
  assert.equal(none.data.features['repeater-routing'].status.state, 'no_upstream');
  assert.equal((await r('root/repeater-routing/_mock', 'POST', {state: 'bogus'})).status, 400);
  assert.equal((await r('root/repeater-routing/other', 'POST', {})).status, 404);
  const off = (await r('root/repeater-routing', 'POST', {enabled: false})).data.features['repeater-routing'];
  assert.equal(off.status.state, 'waiting');
});
