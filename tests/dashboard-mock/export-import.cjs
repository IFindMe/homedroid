'use strict';
// Mock of /api/export-import (ExportImport.kt + ExportImportCore.kt): the installed modules, the phone's volumes,
// exports as .tar.gz entries, and the export/import jobs. A destination under a folder called "full" simulates a
// drive without room (the job fails), one under "gone" a drive that was unplugged and "/storage/ABCD-1234" one
// that needs All files access; the real phone refuses both before the job starts.
const zlib = require('node:zlib');
const FOLDER = 'Homedroid exports', EXT = 'tar.gz', META_NAME = 'homedroid-export.json', FORMAT = 1;
const VOLUMES = [
  {label: 'Phone storage', path: '/storage/emulated/0', removable: false, free: 98_311_221_248, needsAccess: false},
  {label: 'USB drive', path: '/storage/7A1B-22F0', removable: true, free: 12_884_901_888, needsAccess: false},
  {label: 'SD card', path: '/storage/ABCD-1234', removable: true, free: 31_000_000_000, needsAccess: true},
];
const MODULE_ID = /^[a-z0-9][a-z0-9-]{0,63}$/;
const BYTES = 25_165_824; // what a simulated export "takes", like the old backup size

function initial() {
  return {files: {}};
}
const stamp = d => d.toISOString().replace(/[-:]/g, '').replace(/\.\d+Z$/, 'Z');
const fileName = (id, at) => `${id}-${stamp(at)}.${EXT}`;

// A module's programs are its Alpine packages (apps.json update.kind == "apk"), like ExportImportCore.programsOf.
const programsOf = def => (def.update?.kind === 'apk' && def.update.packages?.length) ? def.update.packages : null;
// The version the mock pretends a package is at, so listings and jobs look like the real thing.
const fakeVersion = name => `${name}-1.0-r0`;

function json(p, st) {
  return {names: Object.fromEntries(p.apps.map(a => [a.def.id, a.def.name])),
    modules: p.apps.filter(a => a.installed).map(a => ({id: a.def.id, name: a.def.name, library: !!a.def.storage, programs: !!programsOf(a.def)})),
    volumes: VOLUMES, folder: FOLDER, ext: EXT, metaName: META_NAME, format: FORMAT, running: !!p.job.running};
}

/** Why a destination can't be used, like ExportImport.destinationFor: off any drive, unplugged, or no access. */
function destinationError(dest) {
  if (!dest) return null;
  if (!dest.startsWith('/') || dest.split('/').includes('..') || !VOLUMES.some(v => dest === v.path || dest.startsWith(v.path.replace(/\/+$/, '') + '/')))
    return "That folder isn't on a drive Homedroid can see";
  if (/\/gone(\/|$)/.test(dest)) return "The export destination isn't available: is the drive connected?";
  const vol = VOLUMES.find(v => dest === v.path || dest.startsWith(v.path + '/'));
  return vol && vol.needsAccess ? `Homedroid needs All files access to write to ${vol.label}; allow it in the phone's settings` : null;
}

const confirms = (text, name) => typeof text === 'string' && text.trim().toLowerCase() === String(name).trim().toLowerCase() && !!String(name).trim();

/** Handles /api/export-import[/files|/download|/export|/import|/import-file]; [job] starts a job like the other mock actions. */
function handle(p, method, s, b, {fail, job, query = new URLSearchParams(), raw = Buffer.alloc(0)}) {
  const st = p.exportImport ||= initial();
  if (method === 'GET' && s.length === 1) return json(p, st);
  if (method === 'GET' && s[1] === 'files' && s.length === 2) {
    const id = query.get('module') || '';
    if (!MODULE_ID.test(id)) fail(400, 'Pick a module');
    const dest = query.get('destination') || '';
    if (!dest) return {files: []};
    const err = destinationError(dest);
    if (err) fail(409, err);
    return {files: [...(st.files[id] || [])].sort((a, b) => b.name.localeCompare(a.name))};
  }
  if (method === 'GET' && s[1] === 'download' && s.length === 2) {
    const id = query.get('module') || '';
    const a = p.apps.find(x => x.def.id === id) || fail(404, `There is no module called ${id}`);
    if (!a.installed) fail(409, `${a.def.name} isn't installed`);
    const progs = query.get('programs') === '1' ? programsOf(a.def) : null;
    if (query.get('programs') === '1' && !progs) fail(409, `${a.def.name}'s programs are not Alpine packages, so there is nothing to export`);
    // A gzip of the metadata the real export writes first; enough to prove the download streams bytes.
    const roots = progs ? ['data0', 'rootfs'] : ['data0'];
    const meta = Buffer.from(JSON.stringify({format: FORMAT, module: id, name: a.def.name, time: Date.now(), library: query.get('library') === '1', roots,
      ...(progs ? {programs: {arch: 'aarch64', packages: progs.map(n => ({name: n, version: fakeVersion(n)}))}} : {})}));
    return zlib.gzipSync(meta);
  }
  if (method === 'POST' && s[1] === 'export' && s.length === 2) {
    const a = p.apps.find(x => x.def.id === b.module) || fail(404, `There is no module called ${b.module}`);
    if (!a.installed) fail(409, `${a.def.name} isn't installed`);
    const dest = String(b.destination || '').trim();
    if (!dest) fail(400, 'Pick where to save the export');
    const err = destinationError(dest);
    if (err) fail(409, err);
    if (p.job.running) fail(409, 'Another job is running; wait for it to finish');
    const library = !!b.library, programs = !!b.programs, dir = `${dest}/${FOLDER}/${a.def.id}`, now = Date.now(), file = fileName(a.def.id, new Date(now));
    const progs = programs ? programsOf(a.def) : null;
    if (programs && !progs) fail(409, `${a.def.name}'s programs are not Alpine packages, so there is nothing to export`);
    const full = /\/full(\/|$)/.test(dest);
    const what = ['settings', 'data'].concat(library ? ['library'] : [], progs ? ['programs'] : []);
    const lines = [`${a.def.name}: ${BYTES >> 20} MB of ${what.slice(0, -1).join(', ')} and ${what.at(-1)} to ${dir}`];
    if (progs && !full) lines.push(`Collecting ${a.def.name}'s programs`);
    if (!full) lines.push(`Wrote ${file} (${BYTES >> 20} MB)`);
    const entry = {name: file, time: now, bytes: BYTES, library, programs: progs ? progs.map(n => ({name: n, version: fakeVersion(n)})) : []};
    return job(p, `Exporting ${a.def.name}`, full ? null : () => { (st.files[a.def.id] ||= []).push(entry); },
      lines, full ? {fail: `Not enough space: ${a.def.name} needs about ${BYTES >> 20} MB and the drive has 3 MB free`} : {});
  }
  if (method === 'POST' && s[1] === 'import' && s.length === 2) {
    const a = p.apps.find(x => x.def.id === query.get('module')) || fail(404, `There is no module called ${query.get('module')}`);
    if (!confirms(query.get('confirm'), a.def.name)) fail(400, "Type the module's name to confirm");
    if (!raw.length) fail(400, 'The upload did not finish');
    if (p.job.running) fail(409, 'Another job is running; wait for it to finish');
    return importJob(p, a, `upload.tar.gz`, job);
  }
  if (method === 'POST' && s[1] === 'import-file' && s.length === 2) {
    const a = p.apps.find(x => x.def.id === b.module) || fail(404, `There is no module called ${b.module}`);
    if (!confirms(b.confirm, a.def.name)) fail(400, "Type the module's name to confirm");
    const dest = String(b.destination || '').trim();
    if (!dest) fail(400, 'Pick where the exports are kept');
    const err = destinationError(dest);
    if (err) fail(409, err);
    if (p.job.running) fail(409, 'Another job is running; wait for it to finish');
    const entry = (st.files[a.def.id] || []).find(f => f.name === b.file);
    if (!entry) fail(404, "That export isn't in the folder");
    return importJob(p, a, entry.name, job, entry);
  }
  fail(404, 'no such endpoint');
}

/** The import job both endpoints share: restores the file's programs, installs a missing module first, then replaces its data. */
function importJob(p, a, file, job, entry) {
  const fresh = !a.installed;
  const progs = entry?.programs;
  const lines = [...(progs?.length ? [`Restoring ${a.def.name}'s programs: ${progs.map(x => `${x.name} ${x.version}`).join(', ')}`] : []),
    ...(fresh ? [`Installing ${a.def.name} first`] : []),
    `Replacing ${a.def.name}'s data with ${file} (${BYTES >> 20} MB)`, `${a.def.name} imported`];
  return job(p, `Importing ${a.def.name}`, () => { a.installed = a.enabled = true; }, lines);
}
module.exports = {handle, VOLUMES, FOLDER, EXT, META_NAME, FORMAT};
