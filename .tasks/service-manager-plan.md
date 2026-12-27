# Plan: remove “control panel”, add Service Manager (DRAFT — awaiting approval)

Branch: `cleanup-feature-2`. No implementation yet.

## 1. What “control panel” actually is today

It is **not a page**. It is the phone's WebView host:

- `DashboardActivity.kt` — slim app bar (“Control panel” title + error strings) + `WebView`
  into the local dashboard. `pages` allowlist gates deep links.
- Visible label only in two places: `MainActivity` quick-action tile
  (`home_control_panel` / `home_control_panel_body`, opens `#dashboard`) and the
  `DashboardActivity` chrome. The hero “Open dashboard” address also opens it.
- Internal technical wording (“the phone's own control panel”, `panel` cookie,
  loopback firewall exemption in `Dashboard.kt`/`Firewall.kt`/`Http.kt`) is a
  security mechanism, not UI. **Proposal: visible copy only in this cleanup;
  keep the loopback-trust mechanism and its comments.**

## 2. Page inventory (current, post-cleanups)

### Web dashboard — `dashboard.html`, 16 `data-view` pages

| Group | Pages |
|---|---|
| Dashboard | `dashboard` (widget grid) |
| Apps & Services | `modules`, `mail` |
| Files & Data | `files`, `databases`, `documents` (+ external `/share/`) |
| Network & Access | `ddns`, `firewall`, `port-forwarding`, `repeater` |
| Devices | `cluster`, `desktop`, `backups` |
| System | `terminal`, `root`, `settings` |

Plus: login view, logs dialog (`showLogs`), command palette, widget gallery.

### Phone (native)

`MainActivity` (home: hero, vitals, services list, quick actions, tools),
`AppsActivity` (catalog install/update/manage), `SettingsActivity`,
`DashboardActivity` (WebView host), `DockActivity`, `MacroPadActivity`,
`LockActivity`, home-screen `StatusWidget`.

## 3. The duplication problem (services shown in 6 places)

| Surface | Shows | Controls today |
|---|---|---|
| Dashboard → Services widget (`paintServices`, default widget) | every daemon: state, restarts | Open (port), **Logs**, **Restart** only |
| Dashboard → Modules (`modCard`) | core + catalog apps, state badge | enable/disable switch, install, update, remove, clear data, start-order, Minecraft/Tailscale settings, Open, connection |
| Dashboard → Health widget / inspector | counts only | link to `#modules` |
| Phone home services list | every daemon, state pill | tap → sheet: restart + recent output; `(i)` → log sheet |
| Phone AppsActivity cards | installed apps | install, open, turn on/off, update, manage sheet |
| Phone Settings “Services & connections” | Tailscale, repeater, DNS | switches + deep links to Modules/Backups/Port-forwarding |
| Home-screen widget | daemon rows | none (status only) |

**Root cause:** “service” means two different things — a **daemon/process**
(supervisor `Daemon`: `terminal`, `tailscaled`, `<app>` / `<app>-<svc>`) and a
**module** (catalog app or built-in, with install/update/config). Every surface
mixes them, so the same row repeats with different buttons.

## 4. Backend truth (what start/stop would need)

- `Services.enabled()` builds the desired daemon set: `terminal` always,
  `tailscaled` if enabled, one daemon per installed + enabled app process.
- `Supervisor.Daemon` states: `STARTING / RUNNING / BACKOFF / STOPPED`.
  `restart()` kills and immediately loops again. There is **no per-daemon
  stop/start** — `Supervisor.remove()` drops daemons (used by reconcile),
  `halt()` is internal.
- Existing APIs: `GET /api/services` + `GET /api/overview` (polled, cached),
  `GET /api/services/<name>/logs`, `POST /api/services/<name>/restart`,
  `POST /api/modules/<id>/enable|disable` (persistent `Config.isDisabled` +
  reconcile), plus module lifecycle actions in `moduleAction()`.
- `PausedApps` is a transient, job-only hold (updates/clear data) — not a
  user-facing stop. Only built-in core left is `tailscale` (+ non-daemon
  `repeater`); all other “core” entries were removed in prior cleanups.

## 5. Proposed Service Manager

New `data-view` page **“Service Manager”** in the Apps & Services group,
above Modules. One row per **daemon**, grouped/owned by its module
(terminal, Tailscale, each app; multi-service apps show each process).

- Collapsed row: name, state pill, restarts, port chip. Quick actions:
  **Logs**, **Restart**.
- **Clickable expand** (chevron, `aria-expanded`) reveals: Start/Stop,
  enable/disable (module-level, persistent), Open (if running + port),
  last output tail, and module-specific links (Tailscale settings,
  Minecraft settings, Start order, Connection, setup guide) — moved here
  from `modCard` where they are runtime concerns.
- Stop/Start is **temporary** (session-level, does not change the module's
  on/off setting); enable/disable stays **persistent** and lives in Modules.
  The expanded panel must say so, so the two are never confused.

### New backend (Phase 0)

- `Supervisor.stop(name)` / `start(name)` around the existing `halt`/`Daemon`
  machinery, plus a held-daemon set consulted by `ServerService.reconcile`
  so a stopped daemon is not revived by an unrelated reconcile.
- `POST /api/services/<name>/stop` and `…/start`, guarded like `restart`.
  `servicesJson()` gains `held`/`enabled` so the UI can render Start vs Stop.
- Decisions needed: stop **per daemon** (one process of a multi-service app)
  vs per module; whether `terminal`/`tailscaled` may be stopped (recommend:
  block `terminal` stop, warn on `tailscaled`).

## 6. De-duplication (single owner per concern)

| Concern | Owner after change |
|---|---|
| Install / update / remove / clear data / start-order / setup | Modules page (unchanged) |
| Run state, Start/Stop/Restart, Logs, Open | **Service Manager** |
| Dashboard Services widget | summary only (counts + link to Service Manager), or removed from defaults — *needs approval* |
| Phone home services list | compact summary only; sheet gains Start/Stop + “Open in Service Manager” |
| Phone Settings “Services & connections” | keep Tailscale/repeater/DNS; rename group to avoid “services” collision — *needs approval* |
| Home-screen widget | unchanged (read-only) |

## 7. “Control panel” removal

- `home_control_panel*` → `home_service_manager*` (6 locales), tile opens
  `#services`; `DashboardActivity` title/errors → “Dashboard”.
- README/site/docs wording updated; internal loopback-trust comments kept.
- New page id must be added to: nav, `DirectLinksCore.TABS`,
  `DashboardActivity.pages`, mock server + fixtures, `POLL`/`registerPage`,
  `tests/i18n-migrated.txt` only if fully localized (dashboard copy in
  `DASH_ROWS`, en/pt-BR/ar/ru).

## 8. Phases

0. Backend stop/start + `SupervisorCore`/`Dashboard` tests.
1. Web Service Manager page + mock parity + Node tests.
2. Phone: tile rename, home sheet Start/Stop + link.
3. Dedupe: widget summary, Modules card trim, Settings group rename.
4. Docs/site/README + i18n parity. Verify each phase:
   `node --test tests/*.test.cjs` and
   `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug`.

## 9. Open questions (approval needed)

1. Page id/placement: `services` under Apps & Services, above Modules?
2. Stop semantics: temporary + per-daemon, or persistent + per-module?
3. Dashboard Services widget: summary-only, or remove from defaults/gallery?
4. Phone home: keep compact list + expanded sheet, or drop the list entirely?
5. May `terminal` / `tailscaled` be stopped from the UI?
