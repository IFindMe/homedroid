'use strict';
// "Update modules automatically" and its daily window: the settings schedule on the mock API, the
// settings-card markup and the change handlers. The window/day/DST decisions are JVM-tested
// (AutoUpdateCoreTest); this covers the mock API and the dashboard UI.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
const script = html.split('<script>')[1].split('</script>')[0];
const section = (from, to) => script.slice(script.indexOf(from), script.indexOf(to, script.indexOf(from)));

async function fixture(t) {
  const server = createMockServer({log() {}, delayMs: 5, jobStepMs: 1, stopMs: 20});
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  t.after(() => { server.closeAllConnections(); server.close(); });
  const request = async (route, method = 'GET', body) => {
    const res = await fetch(base + '/api/' + route, {method, headers: {Authorization: 'Bearer demo', ...(body === undefined ? {} : {'Content-Type': 'application/json', 'X-Homedroid-Request': '1'})}, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: res.status, data: await res.json()};
  };
  return {server, request};
}

test('the module auto-update schedule is off by default', async t => {
  const f = await fixture(t);
  const s = (await f.request('settings')).data;
  assert.deepEqual(s.modulesAuto, {enabled: false, start: '03:00', hours: 2, days: [1, 2, 3, 4, 5, 6, 7]});
});

test('settings saves only the posted module fields and rejects bad input', async t => {
  const f = await fixture(t);
  for (const bad of [{modules: 'on'}, {modules: {enabled: 'on'}}, {modules: {start: '25:00'}},
    {modules: {start: '3pm'}}, {modules: {hours: 0}}, {modules: {hours: 7}}, {modules: {hours: '2'}}, {modules: {hours: 1.5}},
    {modules: {days: []}}, {modules: {days: [0]}}, {modules: {days: [8]}}, {modules: {days: 'mon'}}]) {
    assert.equal((await f.request('settings', 'POST', bad)).status, 400, JSON.stringify(bad));
  }
  assert.deepEqual((await f.request('settings')).data.modulesAuto, {enabled: false, start: '03:00', hours: 2, days: [1, 2, 3, 4, 5, 6, 7]});
  const ok = await f.request('settings', 'POST', {modules: {enabled: true, start: '22:30', hours: 6, days: [6, 7, 6]}});
  assert.equal(ok.status, 200);
  assert.deepEqual((await f.request('settings')).data.modulesAuto, {enabled: true, start: '22:30', hours: 6, days: [6, 7]});
  // An unrelated save leaves the schedule alone.
  await f.request('settings', 'POST', {autostart: false});
  assert.deepEqual((await f.request('settings')).data.modulesAuto, {enabled: true, start: '22:30', hours: 6, days: [6, 7]});
  await f.request('settings', 'POST', {modules: {enabled: false}});
  assert.deepEqual((await f.request('settings')).data.modulesAuto, {enabled: false, start: '22:30', hours: 6, days: [6, 7]});
});

const markupContext = extra => {
  const calls = [], toasts = [];
  const ctx = vm.createContext({
    esc: s => String(s ?? '').replaceAll('<', '&lt;'), dashLocale: () => 'en', toast: (m, bad) => toasts.push([m, bad]),
    api: async (path, options) => { calls.push({path, options}); return {}; }, renderSettings: async () => {}, settingsLoaded: true,
    showApp() {}, showLogin() {}, ...extra,
  });
  vm.runInContext(section('// ---- Module auto-updates', "api('status', {local: true})"), ctx);
  return {ctx, calls, toasts};
};

test('the settings card shows the module toggle, with the window only when enabled', () => {
  const {ctx} = markupContext();
  const off = vm.runInContext(`autoUpdateMarkup({enabled: false, start: '03:00', hours: 2, days: [1,2,3,4,5,6,7]})`, ctx);
  assert.match(off, /Update modules automatically/);
  assert.match(off, /data-key="modulesEnabled" >/);
  assert.doesNotMatch(off, /data-update-window/);
  assert.doesNotMatch(off, /silentInstall|autoUpdate/, 'the Homedroid self-update switches are gone');
  const on = vm.runInContext(`autoUpdateMarkup({enabled: true, start: '22:30', hours: 6, days: [6,7]})`, ctx);
  assert.match(on, /data-key="modulesEnabled" checked/);
  assert.match(on, /name="start" value="22:30"/);
  assert.match(on, /<option value="6" selected>6 hours<\/option>/);
  assert.match(on, /value="6" data-change="updWindow" checked/);
  assert.match(on, /value="1" data-change="updWindow" >/);
  assert.equal((on.match(/name="day"/g) || []).length, 7);
  // No schedule saved yet: the defaults render, not a crash.
  assert.match(vm.runInContext('autoUpdateMarkup(undefined)', ctx), /Update modules automatically/);
});

test('changing the switch or the window posts modules to settings', async () => {
  const {ctx, calls, toasts} = markupContext();
  await vm.runInContext(`updSettingChange({dataset: {key: 'modulesEnabled'}, checked: true})`, ctx);
  assert.deepEqual(JSON.parse(JSON.stringify(calls.map(c => [c.path, c.options.method, c.options.body]))), [
    ['settings', 'POST', {modules: {enabled: true}}],
  ]);
  calls.length = 0;
  await vm.runInContext(`updWindowChange({closest: () => ({querySelectorAll: () => [{value: '1'}, {value: '3'}], querySelector: s => s === '[name=start]' ? {value: '04:15'} : {value: '3'}})})`, ctx);
  assert.deepEqual(JSON.parse(JSON.stringify(calls[0].options.body)), {modules: {start: '04:15', hours: 3, days: [1, 3]}});
  assert.equal(toasts.at(-1)[0], 'Update window saved'); assert.ok(!toasts.at(-1)[1]);
  calls.length = 0;
  await vm.runInContext(`updWindowChange({closest: () => ({querySelectorAll: () => [], querySelector: () => ({value: '3'})})})`, ctx);
  assert.equal(calls.length, 0, 'no day chosen: nothing is saved');
  assert.equal(toasts.at(-1)[0], 'Choose at least one day'); assert.equal(toasts.at(-1)[1], true);
});

test('a failed save shows the phone\'s message', async () => {
  const {ctx, toasts} = markupContext({api: async () => { throw new Error('Invalid automatic module update settings'); }});
  await vm.runInContext(`updSettingChange({dataset: {key: 'modulesEnabled'}, checked: true})`, ctx);
  assert.equal(toasts.at(-1)[0], 'Invalid automatic module update settings'); assert.equal(toasts.at(-1)[1], true);
});

test('the phone no longer installs Homedroid updates itself', () => {
  const manifest = fs.readFileSync('app/src/main/AndroidManifest.xml', 'utf8');
  assert.doesNotMatch(manifest, /UPDATE_PACKAGES_WITHOUT_USER_ACTION|REQUEST_INSTALL_PACKAGES/);
  assert.ok(!fs.existsSync('app/src/main/java/dev/homedroid/Updater.kt'), 'Updater.kt is gone');
  const dashboard = fs.readFileSync('app/src/main/java/dev/homedroid/Dashboard.kt', 'utf8');
  assert.doesNotMatch(dashboard, /Updater\./);
});
