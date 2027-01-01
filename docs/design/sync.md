# Sync — cluster-wide module data replication and failover

Status: **design approved** (decisions locked with the user, 2026-12-30). Phase 1 implements
replication + manual takeover; phase 2 adds designated auto-failover.

## Summary

A new **Sync** page (System category) lets the user select catalog modules whose data is
replicated, continuously and in near real time, to **every other phone in the cluster**. The
module runs on exactly one phone (the *owner*); every other phone holds a **read-only replica**.
If the owner dies, any replica can **take over** (phase 1: one tap; phase 2: automatic for a
designated fallback after ~5 minutes offline) and come up with the latest data.

Replication is done by a **hidden Syncthing instance** per phone (separate from the user's
Syncthing module), orchestrated automatically by Homedroid over the existing cluster mTLS
channel. The cluster also gains a **one-instance rule**: a catalog module may run on at most one
phone in the cluster at a time, enforced cluster-wide for every module.

## Goals

- Selected modules' `appdata/<id>` folders replicate to all cluster phones, continuously
  ("real time, all time"), seeded chunked/resumable for big folders.
- The fallback replica is **read-only by design** — an emergency copy that cannot corrupt the
  owner, even through a bug.
- **One instance of any module cluster-wide** ("the cluster device has a manager of running
  services"): starting a module on a phone that is not its owner is blocked, or goes through an
  explicit takeover.
- Owner dies → replica takes over with the latest data; the old owner, when it returns, is
  **fenced** and can never overwrite the new owner.
- Robustness first: fencing, versioning, atomicity, resumable transfers, deterministic merge
  rules, no silent data loss.

## Non-goals (phase 1)

- Not `@storage` library volumes (media/photos live on movable storage; v1 syncs `appdata` only).
- Not bidirectional merge of two *running* instances (that is split-brain by definition).
- Not automatic failover (phase 2) and not per-module fallback thresholds (fixed ~5 min).
- Not syncing module *installations* — the module must already be installed on the replica
  (installing it there is a normal catalog install; only its data arrives via sync).

## Locked decisions

| # | Decision | Choice |
|---|----------|--------|
| 1 | One-instance rule scope | **All catalog modules, cluster-wide** (Syncthing engine instances are infrastructure, exempt) |
| 2 | Replication engine | **Separate hidden Syncthing instance** per phone (own binary dir, config, ports) |
| 3 | Auto-failover | **Opt-in per module** (shipped): the storage dialog's *Shared data* category points a foreign-owned module at the owner's copy; the owner beats with its running modules every 10 s, and a replica runs the module on the copy once the beats stop for 25 s (owner gone) or a beat excludes it (owner stopped it there). The module stops here again the moment the owner runs it. No designated fallbacks; ownership never changes |
| 4 | Sync scope | **All cluster devices**: owner shares to every member; every member receives read-only |
| 5 | Failover UX | The *Shared data* option in the app's **Change** dialog (shown only for a shared-in match); **no takeover button** — failover is automatic and reverses itself when the owner returns |

## User scenario

vaultwarden runs on device1 (owner). device2 and device3 are paired cluster phones with
read-only replicas of vaultwarden's data. The user opts device2 into failover from vaultwarden's
Change dialog → **Shared data from device1**. device1's battery dies: its heartbeats stop, and
device2 notices within ~25 s — it flips the copy read-write (its `@data` binds point there) and
starts vaultwarden, with data current to the last replicated write; registry ownership is still
device1's. When device1 comes back and starts vaultwarden, the next heartbeat reaches device2,
which stops vaultwarden there and flips the copy read-only again — what device2 wrote flowed back
to device1 through Syncthing. A module never runs on two phones, and no ownership change is
needed for any of it.

## Architecture

### 1. SyncEngine — the hidden Syncthing (new: `SyncEngine.kt`, `SyncEngineCore.kt`)

- A built-in daemon following the **Tailscale pattern** (`Tailscale.kt`: `Spec` + Supervisor +
  pinned binary): Syncthing **v2.2.0 cross-compiled from source** by `native/build.sh`
  (`GOOS=android`, headless `noassets` build — the engine is orchestrated over its REST API, the
  web GUI is not part of it; `libsyncthing.so` ships per ABI inside the signed APK, so there is
  no runtime download and no hash to verify at run time). Built like the other Go daemons
  because a pure-Go Linux binary would read `/etc/resolv.conf`, which Android does not have.
- Own everything, so it never collides with the user's Syncthing catalog module:
  - binary/config: `<root>/sync-engine/` (config.xml, database, https certs),
  - ports: API/GUI `127.0.0.1:8385`, sync `22001/tcp`, discovery `21028/udp`
    (the catalog module uses 8384 / 22000 / 21027),
  - lifecycle: started when ≥1 module is selected for sync, stopped when none is (`SyncCore.engineDesired`);
    a crash is restarted by the normal daemon supervision,
  - no telemetry: global discovery, relays and upgrade checks are off; peers are connected at the
    static addresses the cluster already knows.
- Runs unprivileged like tailscaled; no chroot needed.
- Resource estimate (for README/site): ≈ 40–80 MB resident while running; CPU near zero when
  idle, bursty during seeding.

### 2. SyncCoordinator — orchestration (new: `Sync.kt`, `SyncCore.kt`)

Per-phone component (started with the server, like `Supervisor`/`Tailscale`):

- Talks to the **local** SyncEngine over its loopback REST API (device ID, folder config,
  completion %, scan state).
- Talks to **peers** over the cluster channel (new `/cluster/sync/*` routes, mTLS as today):
  device-ID exchange, share/unshare/flip commands, ownership registry push/pull.
- Pure logic (registry merges, role plans, conflict detection, takeover/take-back state
  machines, convergence gates) lives in `SyncCore.kt` with zero Android imports and JVM tests,
  per the repo's testable-core rule.

### 3. What is synced

- The module's **`Apps.dataDir(app)`** = `<root>/appdata/<app.id>` — the same absolute path on
  every phone (same package), so Syncthing needs no path mapping.
- Syncthing folder id `homedroid-<moduleId>`, label `Homedroid sync: <module name>`.
- Owner: folder shared read-write. Replicas: the same folder accepted **read-only** (Syncthing
  receive mode — a replica never sends changes back; local edits on a replica are overwritten
  by the owner's version, which the UI states plainly).
- **Versioning (trash) is enabled on replica folders** (staggered versioning): corrupted or
  deleted files on a replica are recoverable, never silently lost. Delete propagation stays on
  (the owner is the truth) but the trash window limits the damage.
- Only modules with a non-trivial `appdata` directory are offered (the Shared data page lists catalog
  modules and shows each one's data size; huge folders are flagged before the first seed).

### 4. Ownership registry — the cluster-wide one-instance rule (new state)

- Per phone, `<root>/sync-registry.json`: for each catalog module id,
  `{owner: <phone id>, epoch: <int>, updatedBy, updatedAt}`.
- **Default** (no cluster, or first phone): the phone owns every installed module (epoch 0).
- **Claims** bump the epoch and carry the claimer's id. Merge rule (deterministic, no consensus):
  higher epoch wins; ties break on the lexicographically greater phone fingerprint. A record
  that loses a merge is simply superseded — that is the **fencing**.
- **Propagation**: every change is pushed to all members (`POST /cluster/ownership`,
  best-effort with a small retry queue); the full registry is exchanged on pairing, on member
  changes, and on SyncEngine hello; the Shared data page fetches it on open. Enforcement always reads
  the **local** file (last known state) — documented window: a phone that has been offline
  since the last push enforces against stale ownership until it reconnects.
- **Enforcement point**: `ServerService`'s desired-daemon computation (the input to
  `Supervisor.reconcile`). A catalog module whose registry owner is another phone is **not in
  desired** — it stays stopped with status "Owned by \<phone name\>" — whether or not that
  phone is reachable. Starting it anywhere else is a **takeover** (below), never implicit.
  Boot-time reconcile therefore cannot split-brain: a phone rebooting does not auto-start a
  module owned by another phone.
- **Pairing conflict**: if two phones both have the same module installed+enabled when they
  first exchange registries, the module is marked **conflict** (no winner chosen by magic):
  both keep running until the user picks one on the Shared data page ("choose which phone keeps
  vaultwarden"); the loser's module is then stopped after confirmation and the registry updated
  (epoch++). Existing multi-phone setups upgrading into this feature surface the same way —
  nothing is killed silently on upgrade.
- Exempt: the SyncEngine instances (infrastructure, not catalog modules), core daemons
  (server, tailscaled, Alpine), and the cluster itself.

### 5. Cluster channel additions (`Cluster.kt` routes)

- `POST /cluster/sync/registry` — a member pushes its registry **and its engine device id**;
  this phone merges, stores the sender's device id and answers with the merged registry and its
  own device id. One exchange converges both ownership and device discovery — no separate hello.
- `GET /cluster/sync/registry` — pull the local registry (Shared data page open).
- `POST /cluster/sync/command` — `{cmd, module}` with `cmd` ∈ `make-read-write`,
  `make-read-only`, `release` (owner stops its module; ownership moves with the next claim),
  `start-module` (takeover handoff). Each phone applies the command to its **local**
  SyncEngine/Supervisor and answers whether it did; the caller drives the sequence.
  (The earlier `share`/`unshare` ideas are not needed: folder device lists are recomputed from
  the registry and the member list on every apply.)
- Everything rides the existing mTLS peer transport (`peerJson`); no new ports, no new trust.

### 6. Flows

**Enable sync for a module** (Shared data page switch): the engine ships in the APK (nothing to
install); ensure it is running here and on every member, exchange device ids (registry
exchange), owner shares the folder with every member; every member accepts it read-only;
seeding starts (Syncthing: chunked, hashed, resumable; the page shows completion % and speed).

**New phone joins the cluster**: after pairing, coordinators hello; every synced module's
folder is shared to the newcomer read-only automatically; it seeds from the owner.

**Member leaves/unpairs**: its shares are removed (owner unshares; the leaving phone's engine
keeps its local copy until the user removes the module data — no remote delete of a phone's
disk by a peer).

**Manual takeover** (phase 1, any replica):
1. If the current owner is reachable: send `release` + `start-module` handoff (owner stops its
   module, frees ownership). Timeout → proceed anyway (the owner may be dying).
2. Flip this phone's folder to read-write (local SyncEngine API).
3. Claim: `owner = self`, `epoch = max(local)+1`; push to members (best-effort).
4. Reconcile → the module starts here; this phone becomes the sender, the others' folders are
   flipped to read-only receivers (cluster `sync/command`).

**Old owner returns** (fencing): its reconcile sees a higher-epoch record owned by another
phone → the module is not in desired → stays stopped; status "Owned by \<phone\>". Its replica
folder is re-pointed at the new owner automatically (share flip). No overwrite is possible.

**Take-back** (owner wants control back — any phone can start it, but take-back is explicit):
1. Request take-back on the phone that should become owner.
2. Current owner stops its module (`release`) — data on it is now only on replicas.
3. Wait for **convergence**: the candidate's SyncEngine reports the folder 100% complete
   (all of the current owner's writes have arrived). Refuse/queue while not converged —
   ownership never flips before the data has.
4. Flip ownership (epoch++), make the candidate's folder read-write, start the module there,
   flip the old owner to read-only receiver. If the current owner is unreachable, take-back is
   refused with a clear message (safe default: no convergence check possible).

### 7. Phase 2 outline — `feature/sync-failover`

- Cluster page (or Shared data page): **designate a phone as the fallback** for a module.
- Watchdog in `ServerService`: probe the owner every ~60 s (existing probe path); after **two
  consecutive misses (~5 min)** and only for designated fallbacks: run the takeover sequence
  automatically, then notify (dashboard job + Android notification via the existing cluster
  notification mechanism).
- Hysteresis and guards: never auto-fail over while the fallback itself is unhealthy
  (storage full, module install missing); at most one automatic takeover per owner outage;
  re-probing resumes after a successful takeover.
- UI: fallback designation, failover log, "auto-failed over at \<time\>" notices.

## API surface (phase 1)

Local (dashboard ↔ phone), all behind the normal dashboard auth:

- `GET /api/sync` → `{engine: {state, version}, members: […], modules: [{id, name, size,
  syncEnabled, role: owner|replica|conflict|none, owner, replicas: [{phone, completion,
  lastChange, upToDate}], seeding: {pct, speed}|null}]}`
- `POST /api/sync/enable` `{module, enabled}`
- `POST /api/sync/takeover` `{module}`
- `POST /api/sync/takeback` `{module}`
- `POST /api/sync/resolve` `{module, owner}` (pairing/upgrade conflict)

Long-running work (enable/seed/takeover/take-back) runs as **Jobs** with progress, serialized
on the existing installer/worker executors, and refreshes the registry after completion.

## UI — the Shared data page

- Nav: Files & Data group, entry **Shared data** (`#shared-data`, `data-tab="shared-data"`),
  placed after Files; the `#i-sync` icon. (Replaced the original System-group **Sync** page.)
- States: not paired → "Pair phones in Cluster to share data" + link; paired → engine chip plus
  two sections.
- **Shared out**: modules this phone owns or can claim — name, data size, **share switch**, and
  the replicas' freshness (completion % per member) while sharing is on. A conflict resolves right
  here on the module it concerns ("choose which phone keeps \<module\>").
- **Shared in**: modules another phone owns — "Owned by \<phone\>" chip and the
  **Available offline** switch, which keeps an up-to-date read-only copy of the data here (the
  module itself keeps running only on its owner) with a seeding progress bar while it seeds. A
  foreign-owned module shows here even when this phone does not have it installed (sync replicates
  data, not installations): the row appears greyed out with a "Not installed here" tag and the
  reason, so a share is never invisible. Symmetrically, **Shared out** marks members known not to
  have the module with a greyed "not installed" replica chip instead of a completion figure.
- Copy: every string in `DASH_ROWS` with **en / pt-BR / ar / ru** rows from the first change
  (`docs/i18n.md`); `tests/sync.test.cjs` enforces the four-language parity like
  `tests/wgeasy.test.cjs` does; mock support in `tests/dashboard-mock/` + render/action tests
  with the strict stand-in DOM (`tests/standin-dom.cjs`).

## Implementation plan — phase 1 (each step its own verified commit)

1. This spec (`docs/design/sync.md`).
2. `SyncCore.kt` + `SyncCoreTest.kt`: registry merge/fencing (epoch, deterministic tie-break),
   role plans, conflict detection, takeover/take-back state machine incl. the convergence gate,
   desired-filter logic. Pure JVM tests, no Android imports.
3. Registry persistence (`sync-registry.json`) + cluster routes (`/cluster/ownership`,
   `/cluster/sync/hello`, `/cluster/sync/command`) + propagation queue; `ClusterCore` state
   tests.
4. Enforcement in `ServerService`'s desired computation + "Owned by \<phone\>" status; boot
   behavior verified (no auto-start of foreign-owned modules).
5. `SyncEngine.kt`/`SyncEngineCore.kt`: pinned binary install (SHA-256, per-arch), Spec,
   Supervisor wiring, lifecycle (run ⇔ ≥1 synced module), dedicated ports/config dir.
6. `Sync.kt` coordinator: local REST orchestration (device exchange, share/unshare, rw/ro
   flips, completion queries), cluster command application.
7. `Dashboard.kt`: `/api/sync*` endpoints + Jobs wiring.
8. Dashboard Shared data page: nav entry, icon, render states, copy (4 languages).
9. `tests/sync.test.cjs` + `tests/dashboard-mock/` support + mock tests.
10. Takeover/take-back end-to-end incl. graceful handoff and conflict resolution UI.
11. Docs: README (feature section, resource table, network-section note), `docs/guides/sync.md`
    user guide, `resources.json` if the pattern requires it for built-in services.
12. Two-emulator verification (below) + fixes.

Phase 2 branches off `main-v1` after phase 1 merges: `feature/sync-failover`.

## Test plan

- **JVM** (`SyncCoreTest`, registry/cluster tests): fencing (stale epoch loses, tie-break
  deterministic), conflict detection, takeover/take-back sequences, convergence gate,
  desired-filter (owner reachable / unreachable / self), malformed registry recovery.
- **Node** (`tests/sync.test.cjs`): page wiring, four-language copy parity, render states
  (unpaired, none, owner, replica, conflict, seeding), actions against the mock; strict
  stand-in DOM (no fabricated ids); mock `/api/sync` parity (`tests/dashboard-mock.test.cjs`).
- **Emulators**: two AVDs (`homedroid` + a second), paired; enable sync for a small module;
  verify seed completes, replica is genuinely read-only (local edit gets overwritten), manual
  takeover starts the module on the replica, the old owner demotes itself on reconnect without
  overwriting, take-back waits for convergence. Reported honestly: emulator-verified vs
  phone-verified.
- **Phone** (user): real failover with device1 powered off.

## Risks and honest limits

- **Hot files**: replicating a running module's data (live SQLite, e.g. vaultwarden) means the
  replica trails by the watcher's latency — a write happening at the exact moment the owner
  dies may be missing (RPO ≈ sub-second on LAN). This is inherent to any async replication;
  versioning/trash on replicas keeps near-miss corruption recoverable. No system can promise
  zero loss here, and this spec does not.
- **Do not edit replica data**: read-only folders overwrite local edits; the UI says so.
- **Battery/CPU**: watchers on selected folders only; Syncthing is efficient but a busy module
  (constant writes) keeps the engine busier. Only selected modules sync — that is the point.
- **Disk**: every replica needs space for the synced data; sizes are shown before seeding.
- **Cluster over WAN** (phones on different networks): Syncthing still works (discovery/global
  discovery, member addresses), latency higher; convergence waits in take-back grow accordingly.
- **Version drift**: the cluster already requires the same Homedroid version across phones;
  the registry format is versioned so a future format change migrates instead of breaking.
- **Port collisions**: dedicated SyncEngine ports; if 8385/22001/21028 are taken the engine
  reports a clear error instead of failing silently.
