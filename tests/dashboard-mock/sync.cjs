'use strict';
// Mock of /api/sync (Sync.kt + SyncEngineCore.kt + SyncCore.kt): the hidden engine's state, the
// ownership registry's effect on module roles, and the user's selection. Nothing is ever started
// and no bytes move. The phone begins with nothing selected and no claims, so every module it
// selects is owned here; adguard — installed and enabled on this phone and both members —
// surfaces as a conflict until someone claims it, like the real SyncCore.conflicts rule.
// Enabling claims (SyncCore.autoClaimAllowed: only when unclaimed or already ours), resolve and
// takeover are claims at the next epoch, and take-back refuses when this phone already owns it.
// Device ids, sizes and completions are deterministic; the offline member never completes.

const ENGINE_VERSION = 'v2.2.0';

function initial() {
  return {selected: new Set(), startedOnce: false, owners: {}, sources: {}};
}

/** A deterministic data size per module id (1 MB to ~500 MB), like the real size cache once filled. */
function sizeOf(id) {
  let h = 7;
  for (const c of id) h = (h * 31 + c.charCodeAt(0)) >>> 0;
  return 1_000_000 + (h % 500) * 1_000_000;
}

/** The installed+enabled module ids of a phone, like Sync.installedEnabled. */
const enabledIds = p => p.apps.filter(a => a.installed && a.enabled).map(a => a.def.id);

function status(p, st, members) {
  const self = p.id;
  // SyncCore.conflicts: enabled on two or more phones the registry does not give to exactly one of them.
  const conflicts = new Set(enabledIds(p).filter(m => members.some(mem => enabledIds(mem).includes(m)) && !st.owners[m]));
  const modules = p.apps.filter(a => a.installed).map(a => {
    const id = a.def.id;
    const owner = st.owners[id] || null;
    const syncEnabled = st.selected.has(id);
    // As Sync.syncStatus/sourceOf: the dataset this phone runs on - the owner phone id it stands
    // by on, or null for its own local data (the storage dialog's radio). Unset defaults to the
    // registry owner when another phone owns it, else local.
    const source = (st.sources && st.sources[id] !== undefined) ? (st.sources[id] || null) : (owner && owner !== self ? owner : null);
    // Standby = this phone actually holds the owner's read-only copy. A foreign-owned module the
    // user pointed at local data runs standalone here, so it has no replica role (SyncCore.serviceRole).
    const standby = owner && owner !== self && source === owner;
    const role = conflicts.has(id) ? 'conflict' : !syncEnabled ? 'none' : (!owner || owner === self) ? 'owner' : (standby ? 'replica' : 'none');
    const m = {
      id, name: a.def.name, size: sizeOf(id), syncEnabled, role, source,
      owner: role === 'replica' ? members.find(x => x.id === owner)?.name || owner : null,
    };
    if (role === 'owner') m.replicas = members.map(mem => ({phone: mem.name, completion: mem.online ? 100 : null}));
    if (role === 'replica') m.seeding = {pct: 2 + ((sizeOf(id) % 96))};
    return m;
  });
  const running = st.selected.size > 0;
  return {
    engine: {state: running ? 'running' : st.startedOnce ? 'stopped' : 'off', version: running ? ENGINE_VERSION : null},
    cluster: {paired: members.length > 0, self, members: members.map(mem => ({id: mem.id, name: mem.name}))},
    modules,
  };
}

function handle(p, method, s, b, {fail, members}) {
  const st = p.sync ||= initial();
  if (method === 'GET' && s.length === 1) return status(p, st, members);
  if (method !== 'POST' || s.length !== 2) fail(404, 'No such sync endpoint');
  const module = String(b.module || '');
  const app = p.apps.find(a => a.def.id === module);
  if (!app) fail(400, 'No such module');
  if (s[1] === 'enable') {
    if (b.enabled) {
      if (!app.installed) fail(400, `${module} is not installed on this phone`);
      st.selected.add(module);
      st.startedOnce = true;
      st.owners[module] ||= p.id; // enabling claims — it never steals from another phone
    } else {
      st.selected.delete(module);
    }
    return {ok: true};
  }
  if (s[1] === 'resolve') {
    const keeper = String(b.owner || '');
    if (!keeper) fail(400, 'Choose which phone keeps the module');
    if (keeper !== p.id && !members.some(m => m.id === keeper)) fail(400, 'That phone is not a cluster member');
    st.owners[module] = keeper; // the user's pick is a claim at the next epoch
    return {ok: true};
  }
  if (s[1] === 'takeover' || s[1] === 'takeback') {
    if ((st.owners[module] || p.id) === p.id) fail(400, 'This phone already owns the module');
    st.owners[module] = p.id;
    return {ok: true};
  }
  fail(404, 'No such sync endpoint');
}

module.exports = {handle, initial, sizeOf, enabledIds, ENGINE_VERSION};