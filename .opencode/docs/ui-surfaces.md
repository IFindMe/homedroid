# UI surfaces map

Where each page lives, how navigation works, and what guards it. Read
`AGENTS.md` (Architecture, i18n, Testing) and `docs/i18n.md` before changing copy.

## Web dashboard — `app/src/main/assets/dashboard.html` (~12.5k lines, 1.3 MB)

Single file, no build step. CSS + HTML + JS in one asset.

- **Shell**: `.shell` grid — sticky sidebar (`.side`, `.nav`) on desktop,
  modal drawer on ≤860 px (`.top` bar + `.nav-open`). 16 page sections
  (`<section data-view="...">`, first is `dashboard`, default visible).
- **Routing**: `route()` toggles `.hidden` on `[data-view]` and sets
  `document.title`; per-page loaders live in `// ---- ...` sections
  (Overview, Modules, Tailscale, Files, Terminal, …).
- **Design tokens**: `:root` scale/spacing/type (`--space-*`, `--text-*`,
  `--r`, `--fs`), 15 skins via `[data-skin]` (homedroid-light/dark, oled,
  midnight, …). Layout/theme/font/density prefs are `data-*` attributes on
  `<html>`, persisted via `GET/PUT /api/ui/prefs` (`hd.prefs` cache).
- **Service Manager** (`data-view="services"`, replaces Modules): static skeleton
  (`#modCore`, `#modApps`, `#modSearch`, `#jobBox`) filled by `drawModuleList()`
  from `GET /api/modules` (`{core, apps, job}`). `modCard()` renders one
  expandable card per module (no per-daemon runtime row). Per-daemon temporary
  stop/start lives only on the phone home service sheet
  (`Supervisor.stopDaemon`/`startDaemon`); enable/disable stays persistent in
  `Config`.
- **Overview**: the Vitals tiles `#ovStats`, painted from GET /api/overview; the page has no
  widget grid any more — Vitals is the only thing on it, and there is no layout editing.
- **Settings**: one form (`#settingsForm`: autostart, memory logs, SSH port,
  DNS, passwords) plus Viewer password, Appearance (Customize…) and App
  updates cards.
- **Copy**: `DASH_ROWS` in `// ---- Dashboard copy` — `[en, pt-BR, ar, ru]`,
  `%1` placeholders; `dashLocale()` picks browser/`localStorage hd.lang`.
- **Guard tests**: `tests/dashboard-redesign.test.cjs` (slices functions by
  `// ----` markers — preserve them), `tests/dashboard-prefs.test.cjs`
  (theme contrast), `tests/dashboard-mock.test.cjs` + `tests/dashboard-mock/`
  (mock server parity), `tests/dashboard-i18n.test.cjs`, `tests/mobile-dashboard.test.cjs`.

## Phone — native Kotlin, code-built Views

| Screen | Activity | Notes |
|---|---|---|
| Overview | `MainActivity.kt` | Hero card (server on/off, dashboard URL), vitals grid, services list, standby clock (`BurnIn`). |
| Services | `DashboardActivity.kt` (`#services`) | No native Apps screen: the bottom-nav Services tab opens the web Service Manager (install/update/remove/clear, start order, Minecraft settings). Phone home keeps a compact service list with a Start/Stop sheet. |
| Settings | `SettingsActivity.kt` | Grouped rows/sheets: language, SSH, DNS, tunnels, passwords, root, repeater. |
| Dashboard (WebView host) | `DashboardActivity.kt` | Slim app bar + `WebView` into the local dashboard (no JS bridge); `pages` allowlist gates deep links (`dashboard`, `services`, `files`, `cluster`, `terminal`, `settings`, `backups`, `root`, `port-forwarding`). The former “control panel” label is gone; the phone home tile is Service Manager. |
| Shared chrome | `MobileUi.kt`, `Views.kt`, `MobileActivity` | `page()` top bar + bottom nav, sheets, snackbar, `setTextIfChanged` idle refresh. |

Design system: `UiTokens.kt` (`TypeStyle`, `Shape` 8/12/16/28/full, `Space`
4 dp scale, `Tone`), `MobileUi` (`ButtonKind` Filled/Tonal/Outlined/Text/
Danger/DangerText, `CardKind`, `GroupLayout`, `M3Switch`), `Icons.kt`.
Palette: dynamic `system_accent*`/`system_neutral*` (Android 12+) with teal
fallback. Migrated (fully i18n) screens: `MainActivity`, `SettingsActivity`,
`MobileUi`, `LockActivity` — see `tests/i18n-migrated.txt`.

## Core vs app modules

`Dashboard.modules()` (`Dashboard.kt`) → `GET /api/modules`:

- **Core ("Built-in")**: `CORE` list — ssh, web (Caddy), tunnel (Cloudflare),
  tailscale — plus appended camera, ai, wol, ir, battery, solver, repeater,
  network. Hard-coded, `installed: true`, toggled via `enabled`.
- **Apps**: `apps.json` → `Apps.parse` → `AppDef` (32 entries). `services`
  empty = single `run` process; else one daemon per service
  (`<id>-<name>`). Update drivers: `apk`, `oci`, `stamp`, `pypi`, `manual`.

## Prior audits (verify — much was already fixed)

- `docs/design/dashboard-critique.md` — original 3,109-line dashboard audit.
- `docs/design/phone-critique.md` — 0.9.5 phone audit (hero, button set,
  bottom sheets, tokens, vitals) — the design-system revamp addressed these.

## i18n rules (summary — `docs/i18n.md` is authoritative)

- Android: every visible string in `values/strings.xml` + `values-pt-rBR`,
  `values-ar`, `values-zh-rTW`, `values-es`, `values-ru`; positional
  `%1$s`/`%1$d` only; `<plurals>` for counts.
- Dashboard: `DASH_ROWS`; Spanish/zh-TW not offered on the dashboard.
- Do not translate: app ids, JSON/API keys, shell/log output, user data,
  upstream product names, URLs.
