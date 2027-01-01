# Cluster sync: replicate a module to every phone

Sync keeps a copy of a module's data on every phone in your cluster, continuously and in near
real time. A module runs on **one** phone — the *owner* — and every other phone holds a
**read-only replica**. If the owner dies, any replica can take over and come up with the latest
data; when the old owner returns, it is fenced and can never overwrite the new one.

Sync is built on a hidden Syncthing engine (v2.2.0) that Homedroid runs and configures for you,
over the same mutual-TLS cluster channel you already use for pairing. It is not the Syncthing
module: it has its own ports, its own config and no web UI of its own.

## Requirements

- At least two phones paired in **Cluster** (Sync without a cluster has nothing to replicate to).
- The module **installed on the replica too** — sync replicates data, not installations. Install
  it from the Service Manager like any other module; its data then arrives by sync.
- Space on every replica for the synced data (the Shared data page shows each module's size before
  you enable it).

## Enable sync for a module

1. Open the dashboard's **Shared data** page (Files & Data group, after Files).
2. Under **Shared out**, flip a module's switch on. The first phone to share a module owns it; the
   engine starts on every phone that shares or keeps a copy, and stops when nothing is shared.
3. On the other phones the module appears under **Shared in**, owned by the first phone — even
   when that phone does not have the module installed: the row then shows greyed out with a
   **Not installed here** tag and the reason, because sync replicates data, not installations.
   Install the module there and flip **Available offline** to keep an up-to-date read-only copy of
   its data on this phone. (If you rather want a standalone copy with the data right now, the
   Cluster page's **Copy…** does that in one step.) Each copy
   seeds from the owner — chunked, hashed and resumable, so a big folder survives interruptions —
   and its row shows seeding progress. The module itself keeps running only on its owner.

On the owner, the **Shared out** row lists every member as a replica chip: members that do not
have the module installed show a greyed **not installed** chip — the honest reason no data is
travelling to them — instead of a completion figure that never arrives.

The owner shares its module's data folder (`appdata/<module>`) with every member; replicas never
send anything back. **Do not edit replica data**: local edits are overwritten by the owner's
version, and replicas keep 30–60 days of file versions (staggered trash) so corruption or
accidental deletion stays recoverable.

## One module, one phone

A catalog module runs on at most one phone in the cluster at a time. Enabling a module on a phone
that is not its owner does not start it — the Shared data page and the job log say which phone
owns it. Moving a module is an explicit act:

- **Take over** (on a replica): promote this phone to owner now. If the current owner answers, it
  is asked to stop its module first; if it is unreachable (a dead battery, say), the takeover
  proceeds anyway — that is the failover case. The old owner, when it returns, sees the new
  ownership and stays stopped; its copy converges to the new owner on its own.
- **Take back** (on a replica, owner alive): move ownership back the safe way — the current owner
  stops first, then this phone waits until its copy has fully caught up (Syncthing convergence)
  before ownership moves. Refused while the owner is unreachable or the copy has not converged.

Automatic failover (a designated phone taking over after ~5 minutes of silence) is not part of
this release; takeover is one tap, always explicit.

## Conflicts

If two phones have the same module installed and enabled and no phone owns it yet — for example
after pairing two phones that both ran it, or after upgrading an existing multi-phone setup into
sync — the Shared data page marks the module **Conflict** and offers a choice: *keep on this phone* or
give it to a member. Nothing is stopped until you choose. The loser's module stops after the
confirmation, and the registry is updated so the rule holds everywhere.

## What syncs, and what does not

- Syncs: the module's persistent data folder (`appdata/<module>` — databases, settings, uploads
  that live there).
- Does not sync: `@storage` library volumes (media and photos on movable drives), module
  installations, or anything outside the module's data folder.
- Hot files: replicating a *running* module's data (a live SQLite database, say) means the replica
  trails by the watcher's latency — a write happening at the exact moment the owner dies may be
  missing. Versioning on replicas keeps near-miss corruption recoverable; no replication system
  can promise zero loss here, and this one does not.

## Resources and ports

- The hidden engine keeps ≈ 40–80 MB resident while it runs; CPU is near zero when idle and
  bursty while seeding or scanning a big folder.
- It listens on sync port **22001/tcp** and discovery port **21028/udp** (the Syncthing *module*
  uses 22000/21027 — they never collide), and its API stays on `127.0.0.1:8385`.
- No telemetry: global discovery, relays and upgrade checks are off. Phones connect to each other
  at the addresses the cluster already knows.

## Where the state lives

Per phone: `sync-registry.json` (who owns what, at which epoch), `sync-devices.json` (each
member's engine id) and `sync-engine/` (the engine's config and database) under Homedroid's data
folder. The registry merges deterministically on every phone — higher epoch wins, ties break on
the greater phone id — so all phones converge on one owner without any coordination, and an old
owner's stale claims lose forever.