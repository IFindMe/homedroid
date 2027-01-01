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
  return {selected: new Set(), startedOnce: false, owners: {}, sources: {}, sharedRuns: {}, failover: {}};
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
    const ownerId = st.owners[id] || null;
    const syncEnabled = st.selected.has(id);
    // As Sync.sourceOf: the dataset this phone runs on - the owner phone id whose read-only copy it
    // holds ("Available offline" on the Shared data page), or null for its own local data. Unset
    // means local: holding a copy is opt-in.
    const source = (st.sources && st.sources[id] !== undefined) ? (st.sources[id] || null) : null;
    // One owner, the others shared-in (SyncCore.sharedSection): a foreign-owned module with the
    // switch on is a standby replica; without it the module runs standalone on local data.
    const sharedIn = ownerId != null && ownerId !== self;
    const standby = sharedIn && source === ownerId;
    const role = conflicts.has(id) ? 'conflict' : !syncEnabled ? 'none' : sharedIn ? (standby ? 'replica' : 'none') : 'owner';
    const m = {
      id, name: a.def.name, size: sizeOf(id), syncEnabled, role, installed: true, source, ownerId,
      ownerName: sharedIn ? members.find(x => x.id === ownerId)?.name || ownerId : null,
      // The Shared data page's two switches (SyncCore.sharingSwitch/availableOfflineSwitch).
      sharing: syncEnabled && !sharedIn,
      availableOffline: syncEnabled && standby,
    };
    if (role === 'owner') m.replicas = members.map(mem => {
      // As Sync's memberPresent sets: what the member has installed, enabled or not. A member
      // without the module gets installed:false — the page greys the chip instead of claiming a
      // completion that never arrives.
      const present = mem.apps.some(x => x.def.id === id && x.installed);
      return {phone: mem.name, completion: present ? (mem.online ? 100 : null) : null, installed: present};
    });
    if (role === 'replica') m.seeding = {pct: 2 + ((sizeOf(id) % 96))};
    return m;
  });
  // Shared-in entries for modules this phone lacks but another phone owns (SyncCore.sharedInMissing):
  // a share is never invisible here — the page shows the row greyed with the reason.
  for (const [id, ownerId] of Object.entries(st.owners || {})) {
    if (ownerId === self || p.apps.some(a => a.def.id === id && a.installed)) continue;
    const def = p.apps.find(a => a.def.id === id)?.def;
    if (!def) continue;
    modules.push({
      id, name: def.name, size: null, syncEnabled: false, role: 'none', installed: false, source: null,
      ownerId, ownerName: members.find(x => x.id === ownerId)?.name || ownerId,
      sharing: false, availableOffline: false,
    });
  }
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
    // As Sync.setEnabled: an explicit source moves the dataset choice in the same call. A non-empty
    // source must be the phone that owns the module elsewhere; switching available-offline off
    // returns a foreign-owned module to local data ("") so the standby gate lifts.
    const foreignOwner = st.owners[module] && st.owners[module] !== p.id ? st.owners[module] : null;
    if (typeof b.source === 'string' && b.source !== '' && b.source !== foreignOwner) {
      fail(400, `Only the phone that owns ${app.def.name} in the cluster can be its standby source`);
    }
    if (b.enabled) {
      if (!app.installed) fail(400, `${module} is not installed on this phone`);
      st.selected.add(module);
      st.startedOnce = true;
      st.owners[module] ||= p.id; // enabling claims — it never steals from another phone
      if (typeof b.source === 'string') st.sources[module] = b.source;
    } else {
      st.selected.delete(module);
      if (foreignOwner) st.sources[module] = '';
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