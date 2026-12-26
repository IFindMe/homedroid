---
name: Homedroid UI Refactor
description: Refactor Homedroid GUI/UX — web dashboard (Overview, Modules/Apps, Settings) and phone screens (Overview, Apps, Settings, Control panel). Use for any dashboard.html or Android UI change.
---

# Homedroid UI Refactor

`AGENTS.md` is the source of truth; `docs/i18n.md` governs all new copy.
Full surface map: `.opencode/docs/ui-surfaces.md`.

## Two UIs, one product — do not conflate them

| Surface | Files | Pages |
|---|---|---|
| Web dashboard (browser) | `app/src/main/assets/dashboard.html` (single file, no build step) | 16 `data-view` sections: dashboard, services (Service Manager), settings, network, files, … |
| Phone (native, code-built Views) | `MainActivity.kt` (Overview), `SettingsActivity.kt`, `DashboardActivity.kt` (WebView host into the dashboard) | Bottom nav via `MobileUi.page()`; the Services tab opens `DashboardActivity` at `#services` (no native Apps screen) |

Phone design system: `MobileUi.kt` (palette, `ButtonKind`, `CardKind`,
`GroupLayout`, sheets, snackbar) + `UiTokens.kt` (`TypeStyle`, `Shape`, `Space`,
`Tone`) + `Icons.kt`. Shared chrome base: `MobileActivity`.

## Core vs app modules (the "two types")

There is no `system` flag. `Dashboard.modules()` (`Dashboard.kt`) returns
`{core, apps}`:

- **Core / "Built-in"**: hard-coded `CORE` list (tailscale only, plus the non-daemon `repeater`)
  plus appended camera, ai, wol, ir, battery, solver, repeater, network —
  `kind: "core"`, `installed: true`, toggled by `enabled`. Rendered in
  `#modCore`.
- **Catalog apps**: `apps.json` (32 entries, `Apps.parse` → `AppDef`) —
  `kind: "app"`, installable/removable. Rendered in the Service Manager
  (`#services`); the phone reaches it through the bottom-nav Services tab.
  Update drivers: `apk`/`oci`/`stamp`/`pypi`/`manual`.

## Hard constraints

- **Preserve `dashboard.html` section markers** (`// ---- ...`) and the slices
  `tests/dashboard-redesign.test.cjs` depends on: `ACT.updateMod` ends right
  before `\n  retry:`; `ACT.checkModUpdates`–`ACT.updateAllMods` end right
  before `\n  toggleMod,`. Keep all existing IDs, API routes, `data-view`
  names, and the mobile drawer / native `dialog` accessibility base.
- **No new dependencies or build step** in `dashboard.html` or the Android
  app (Kotlin stdlib + Android SDK only; `junit`/`org.json` for JVM tests).
- **i18n from the first change**: Android strings in `values/` + every locale
  (`pt-rBR`, `ar`, `zh-rTW`, `es`, `ru`); dashboard copy in `DASH_ROWS`
  (`// ---- Dashboard copy`). Add a screen to `tests/i18n-migrated.txt` only
  when *every* visible string is translated. Never claim full localization.
- **Status parity**: Overview/Apps/Modules must handle all five update
  statuses consistently (`outdated`/`current`/`checking`/`error`/`unknown`).
- New `/api/*` endpoint, module status or dashboard action needs matching
  `tests/dashboard-mock/` + `tests/dashboard-mock.test.cjs` support.

## Safe refactor procedure

1. Inventory first: grep the current renderers (`renderOverview`,
   `drawModuleList`/`modCard`, settings form; `MainActivity.buildHero`,
   `SettingsActivity.bind`) and read the prior audits
   `docs/design/dashboard-critique.md` / `phone-critique.md` — many findings
   were already fixed, so verify before re-proposing.
2. Change one surface at a time, token-first: dashboard CSS tokens
   (`:root`/`[data-skin]`), phone `UiTokens`/`MobileUi`. No inline hex
   scattered through markup.
3. Preserve IDs/API/`data-view`; if a phone deep link is added, update
   `DashboardActivity.pages` allowlist.
4. Verify: `node --test tests/*.test.cjs` (plus `tests/dashboard-redesign.test.cjs`,
   `tests/dashboard-prefs.test.cjs`, `tests/i18n.test.cjs`) and
   `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug`.
   State what was *not* verified on a real device/emulator.
