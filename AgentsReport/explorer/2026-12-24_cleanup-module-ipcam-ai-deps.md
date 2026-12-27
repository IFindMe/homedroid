# Exploration Report — Dependency Map: Remove IPCam ("camera") and AI ("ai")

## TL;DR
- Both features are **core modules** registered manually in `Dashboard.kt` (`core.put(...)`), not entries in `apps.json`; `resources.json` + `tests/resources.test.cjs` enforce exact parity between those core IDs, resource estimates, README.md and site/index.html.
- IPCam is a phone-hardware foreground service (`CameraService` + `CameraPreferences` + 6 helper classes + `androidTest`), with a cluster-wide "All cameras" wall and live/mic/announce APIs.
- AI is a supervisor daemon (`ai-llama` via `Ai.spec`), an OpenAI-compatible API on :8090, local llama.cpp on :8091, and owns `Routines`/`Briefs` (TTS, IMAP, ntfy, Telegram).
- **Hard couplings:** Desktop webcam shares `CameraOwnership` + CAMERA permission + MacroPad/settings copy with IPCam; MCP's `/api/mcp/agent` + `McpCore.agent` + dashboard agent UI + `md()` helper depend directly on `Ai`; `FileBrowser` "AI models" root, `StatusWidget.CORE`, `MainActivity` service labels, `PortForwardCore.BUILTIN_PORTS`, `DirectLinksCore.TABS`, `DashboardActivity.pages`, `ViewerAccessCore` lists, `<queries> TTS_SERVICE`, and `syncCameraNavigation` (shared with WOL/IR nav) all cross-cut.
- `dashboard.html` CSS class `.ipcam-stack`, `.ipcam-actions`, `.ipcam-title`, `.ai-row` are **reused by unrelated pages** — do not delete them with the feature. `// ---- IPCam and settings` is a section marker used by 5 other test files as an end slice.
- Line numbers below are from `HEAD` at start of investigation; the working tree concurrently has IR-removal edits shifting a few lines in `Dashboard.kt`, `Config.kt`, `AndroidManifest.xml`, `dashboard.html`, `resources.json`.

## Step 1: IPCam (`id = "camera"`, CameraService / CameraPreferences)

### 1.1 Dedicated IPCam-only Kotlin files (delete as a unit)
| File | Role / evidence |
|---|---|
| `app/src/main/java/dev/homedroid/CameraService.kt` (704 lines) | Foreground service `camera|microphone`; camera2 capture, live frame loop, `Microphone`, `MotionDetector`, `MotionRecorder`, TTS `announce`, `CameraService.rearm` / `.arm` / `.stop` / `.cameras` / `.directory` (`CameraService.kt:17-50, 116-165, 170-271`) |
| `app/src/main/java/dev/homedroid/CameraPreferences.kt` | `prefs = "ipcam"`, `CameraOptions.parse/json`, per-camera settings + `quotaMb` (`CameraPreferences.kt:7-45`) |
| `app/src/main/java/dev/homedroid/CameraArmCore.kt` | Pure re-arm policy used only by `CameraService.rearm` (`CameraArmCore.kt:8-24`) |
| `app/src/main/java/dev/homedroid/CaptureStore.kt` | Capture quota/pruning; used by `CameraService` + `Dashboard.cameraRoute` |
| `app/src/main/java/dev/homedroid/Microphone.kt` | WAV audio chunk capture; used only by `CameraService` |
| `app/src/main/java/dev/homedroid/MotionDetector.kt` | Frame-difference motion detection; used only by `CameraService` |
| `app/src/main/java/dev/homedroid/MotionRecorder.kt` | Motion-triggered MP4 recorder; used only by `CameraService` |
| `app/src/androidTest/java/dev/homedroid/CameraHardwareTest.kt` | Instrumentation test + `testInstrumentationRunner` in `app/build.gradle.kts:47`; reflects `CameraService` fields (`generation`, `motionRecorder`, `handler`) |
| `tools/camera-hardware-test.ps1`, `tests/IPCAM.md` | Manual hardware test driver / verification checklist |

### 1.2 Kotlin references outside dedicated files
- `app/src/main/java/dev/homedroid/Config.kt:44-51` — `cameraEnabled` (`"camera"`) and `cameraArmed` (`"camera_armed"`) SharedPreferences flags; remove both.
- `app/src/main/java/dev/homedroid/Dashboard.kt`:
  - `:234` route `seg.firstOrNull() == "camera" -> cameraRoute(r, seg.drop(1))`.
  - `:506-509` core module registration `id="camera"`, `name="IPCam"`, `enabled=cfg.cameraEnabled`, `state = ready|needs phone setup`.
  - `:840-846` `modules/<id>/<action>` enable/disable branch (`cfg.cameraEnabled`, `cfg.cameraArmed=false`, `CameraService.stop`).
  - `:1209` `settings()` includes `cameraEnabled` (also read by `syncCameraNavigation` in dashboard.html).
  - `:1264-1314` `cameraRoute`: `GET /api/camera` (state + cameras + storage + files), `GET /api/camera/audio`, `GET /api/camera/files/<name>`, `GET /api/camera/live/frame`, `POST /api/camera/{photo,record,stop,torch,live/start,live/stop,microphone/start,microphone/stop,announce,settings,storage,monitor/start,monitor/stop}`.
- `app/src/main/java/dev/homedroid/ServerService.kt:250` `CameraService.rearm(...)` on startup; `:321` `CameraService.stop(this)` on shutdown.
- `app/src/main/java/dev/homedroid/MainActivity.kt`: `:62` `camera` SwitchRow field; `:131` action tile `R.string.home_camera` → `DashboardActivity.open(this,"camera")`; `:133-136` camera/mic switch group; `:300-322` `toggleCamera()` / `armCamera()` / permission result (`requestPermissions(..., 2)`) with `DisclosureCore.Kind.CAMERA_MIC`; `:353-354` `CameraService.rearm(this, inForeground = true)`; `:491` switch state sync.
- `app/src/main/java/dev/homedroid/DashboardActivity.kt:19` — `pages` set includes `"camera"` (valid deep-link page).
- `app/src/main/java/dev/homedroid/DirectLinksCore.kt:15` — `TABS` includes `"camera"`, `"cameras"` (direct-link allowlist mirrored by `dashboard.html` nav / `SOLO_TABS` and `tests/dashboard-mock/server.cjs:21`).
- `app/src/main/java/dev/homedroid/AppsActivity.kt:113` — hardcoded row subtitle `"SSH, web hosting, tunnels, camera and AI"` (literal, not a string resource).
- `app/src/main/java/dev/homedroid/DisclosureCore.kt:10-11, 19-20, 34-35, 47` — `Kind.CAMERA_MIC` / `Kind.CAMERA` and `MIC = RECORD_AUDIO`; `CAMERA_MIC` only used by `MainActivity` (IPCam), `CAMERA` used by `MacroPadActivity` (desktop webcam) → **must keep `Kind.CAMERA`**.
- `app/src/main/java/dev/homedroid/MobileUi.kt:1113-1114, 1122-1123` — disclosure title/body resource mapping for `CAMERA_MIC`/`CAMERA`.
- `app/src/main/java/dev/homedroid/DockScreen.kt:95`, `UiTokens.kt:241` — only comments about camera cut-outs/display insets (**not** IPCam; leave alone).
- `app/src/main/java/dev/homedroid/Icons.kt:22, 168`, `MacroIcons.kt:9` — `Icon.Camera` / macro icon keyword used by Desktop webcam and MacroPads; keep.
- `app/src/main/AndroidManifest.xml:4-14` — `CAMERA`, `RECORD_AUDIO`, `FOREGROUND_SERVICE_CAMERA`, `FOREGROUND_SERVICE_MICROPHONE`, `uses-feature camera/autofocus/any/microphone`; `:44-47` `<queries><intent><action TTS_SERVICE>` (only CameraService + Routines use TTS); `:129-130` `<service android:name=".CameraService" android:foregroundServiceType="camera|microphone" />`.
  - **Shared with Desktop webcam:** `CAMERA`, `FOREGROUND_SERVICE_CAMERA`, `uses-feature camera*`, `.DesktopWebcamService` (`:81-82`). Only `RECORD_AUDIO`, `FOREGROUND_SERVICE_MICROPHONE`, `uses-feature microphone`, `.CameraService` and `TTS_SERVICE` query are IPCam/Routines-only.
- `app/build.gradle.kts:41` — `applicationId = ... if cameraTest ... "dev.homedroid.cameratest"`; `:47` `testInstrumentationRunner = "dev.homedroid.CameraHardwareTest"` (must be removed/changed with the androidTest).

### 1.3 `dashboard.html` (HEAD line numbers)
- CSS `:347-353` `.ipcam-*` (stack/actions/grid/file/title) — **shared by settings, MCP, network, databases, app updates, routines**; do not delete the classes, only IPCam-specific rules if renamed. `:379-391` live view / capture preview CSS (`.live`, `.vf`, `.capture`, `#preview`). `:1177` `#i-camera` symbol (also used by desktop webcam card at `:1783` and widgets).
- HTML nav `:1296` IPCam link (`data-camera-nav`), `:1297` All cameras link (`data-wall-nav`); `:1474-1480` `data-view="cameras"` page (wallTiles, wallFiles); `:1519` settings hint "IPCam access must be enabled…"; `:1565-1608` `data-view="camera"` page (`cameraStatus`, `liveFrame`, `liveImg`, `liveActions`, `cameraControls`, `cameraSettings`, `cameraStorage`, `cameraQuota`, microphone/announce/cameraFiles); `:1778-1784` Desktop & MacroPads page webcam card mentions "Stop IPCam capture first".
- Copy table `DASH_ROWS` `:1892-3105`: `[1938]` `'IPCam'`, `[1939]` `'All cameras'`, `[2039,2041]` wall descriptions, `[2105]` phone setup hint, `[2136-2143,2157]` camera page copy, `[2235,2238,2239]` desktop webcam copy mentioning IPCam, `[2300,2324,2327,2329,2335-2340]` IPCam settings/status strings, `[2612]` `'Open IPCam'` widget empty state. Four locales (en/pt-BR/ar/ru).
- Preferences/widgets JS `:3301` `ipcam` widget (`IPCam snapshot`), `:3348/3414` `prefs.motion` (unrelated "Reduce motion" accessibility setting — **keep**), `:3362` `case 'ipcam'` (widget prefs), `:3652` `POLL` `camera: 3000, cameras: 5000`, `:3663-3664, 3697, 3702, 3704` routing/polling/stopListening/closeLive/stopWall, `:3849` module icon map `['camera','camera']`, `:5091` module card "Open IPCam" button, `:6333` cluster/reset camera control cache, `:6384` cluster tile title uses `.ipcam-title`, `:7040,7043` `ACT` handlers `wallPhoto`/`wallOpen` (delegate listener), `:7582-7585` `ipcam` widget paint (`captureUrl`, `captureTime`), `:8633`/`:9154+`/`:7802` reuse `.ipcam-stack` (keep).
- Section `:11799-11810` `syncCameraNavigation(settings)` — **partially shared**: also toggles `[data-wol-nav]` and `[data-ir-nav]` (IR removal in progress) and sets global `connectionSettings`; keep WOL/IR behavior, remove `cameraEnabled` / `[data-camera-nav]` / `stopListening()`.
- `:11811` `cameraAction`, `:11972-12358` all IPCam JS: `cameraSettingsMarkup`, `renderCameraSettings`, `renderCamera`, `cameraButton`, `openLive`, `liveLoop`, `closeLive`, `fitLive`, `renderLive`, `// ---- All cameras` (`renderWall`, `startTile`, `tileLoop`, `fitCanvas`, `stopWall`, `captureUrl`, `captureKind`, `captureTime`, `captureRow`, `previewCapture`, `noteNewCapture`, `stopListening`, `pollAudio`, `#listenMic`/`#recordMic`/`#stopMic`/`#announceForm` handlers). `sleep` (`:12072`) and `apiAt` (`:12158`) are used only here. `stopListening()` is also called from `route()`/`:3663`, `refresh()`/`:3723`, `showLogin()`/`:3723`, and cluster change `:6328` — remove those call sites too.
- `ACT` `:6862-7069`: `previewCapture`, `dismissCapture`, `closePreview`, `wallPhoto`, `wallOpen`.

### 1.4 Phone string resources (6 catalogues: `values`, `values-pt-rBR`, `values-ar`, `values-zh-rTW`, `values-es`, `values-ru`)
`app/src/main/res/values/strings.xml`: `ipcam_start` (:17), `ipcam_stop` (:18), `home_camera` (:86), `home_camera_body` (:87), `home_camera_toggle` (:88), `home_camera_toggle_body` (:89), `home_camera_permission` (:119), `home_camera_error` (:120), `home_stop_body` (:112, mentions camera access), `settings_all_modules_body` (:283, "AI, camera…"), `settings_permissions_body` (:320, "Camera, microphone and notifications" — still relevant to desktop webcam), `disclosure_camera_mic_title/body` (:656-657). `disclosure_camera_title/body` (:658-659) are **desktop webcam** — keep.

### 1.5 Config/catalog/docs/build assets
- `app/src/main/assets/resources.json:7` `"camera": {"ram": "50–120 MB", ...}` — remove (enforced by `tests/resources.test.cjs`).
- `README.md`, `README.ar.md`, `README.zh-TW.md`, `site/index.html`, `site/llms.txt`, `site/llms-full.txt`, `site/desktop/index.html`, `site/faq/index.html`, `site/pt-br/faq/index.html`, `site/ru/faq/index.html`, `site/compare/index.html`, `site/guides/desktop/index.html`, `THIRD_PARTY.md`? (no IPCam), `docs/permissions.md`, `docs/desktop-protocol.md`, `docs/guides/macropads.md`, `docs/i18n.md` (:158, :190 camera coverage table), `docs/design/phone-critique.md`, `docs/SECURITY-REVIEW-2.0.0-platform.md`, `docs/releases/v0.8.3.md`, `v0.8.4.md`, `v1.2.1.md`, `CHANGELOG.md`, `CONTRIBUTING.md`, `tools/marketing/guides.json`, `tools/marketing/capture-media-video.mjs`.
  - Historical release notes are documentation-of-record; only current-surface docs need editing for a removal.

### 1.6 Tests
- JVM: `app/src/test/java/dev/homedroid/CameraArmCoreTest.kt`, `CameraPolicyTest.kt`, `DirectLinksCoreTest.kt:12` (TABS list), `DisclosureCoreTest.kt:10-16,40` (CAMERA_MIC + CAMERA; keep CAMERA case for webcam), `PortForwardCoreTest.kt`, `RepeaterCoreTest.kt`, `ViewerAccessCoreTest.kt:40` (`"camera"` in path list); plus `app/src/androidTest/java/dev/homedroid/CameraHardwareTest.kt`.
- Node: `tests/ipcam-dashboard.test.cjs` (entire file, 61 refs; slices from `// ---- IPCam and settings` to `api('status', {local: true}).then(showApp)`), `tests/IPCAM.md`, `tests/dashboard-mock.test.cjs:140,733-744`, `tests/dashboard-redesign.test.cjs:600,843-845`, `tests/mobile-dashboard.test.cjs:71`, `tests/dashboard-i18n.test.cjs:86` (`'IPCam'` in keep set), `tests/diagnostics.test.cjs:10`, `tests/battery-guard.test.cjs:22`, `tests/log-storage.test.cjs:3,11`, `tests/mail-repeater.test.cjs:12`, `tests/dashboard-mock/{fixtures.cjs,server.cjs,extras.cjs,visual-check.cjs,shots.cjs}`, `tests/frigate.test.cjs` (IP camera NVR wording — unrelated), `tests/CLUSTER-AI.md` (cluster camera step).
- **Section-marker coupling:** `// ---- IPCam and settings` is used as the *end slice boundary* by `tests/battery-guard.test.cjs:22`, `tests/diagnostics.test.cjs:10`, `tests/log-storage.test.cjs:11`, `tests/mail-repeater.test.cjs:12`, `tests/ipcam-dashboard.test.cjs:10`. Preserve a marker at that boundary (e.g. `// ---- Settings`) or update all 5 tests.

- **Step 1 status:** [DONE]

## Step 2: AI (`id = "ai"`, Ai.kt / AiCore, llama.cpp, briefing/routines)

### 2.1 Dedicated AI-only Kotlin files
| File | Role / evidence |
|---|---|
| `app/src/main/java/dev/homedroid/Ai.kt` (576 lines) | `AiConfig` (`prefs = "ai"`, encrypted secrets + API key), `Ai` HTTP server on `AiCore.PORT` (8090), chat streaming, providers, downloads, `SERVICE = "ai-llama"`, `spec(ctx)` (`Ai.kt:543-576`) |
| `app/src/main/java/dev/homedroid/AiCore.kt` (198 lines) | `Provider`, model catalog, `PORT = 8090`, `LOCAL_PORT = 8091`, `Target` resolution (`AiCore.kt:53-54, 173`) |
| `app/src/main/java/dev/homedroid/LlamaRuntime.kt` (320 lines) | llama.cpp runtime download/hash/manifest `assets/llama-runtime.json`, `UNSUPPORTED_ANDROID`, `command()` |
| `app/src/main/java/dev/homedroid/LlamaBackendsCore.kt` (54 lines) | CPU-backend `.cpu-backends` symlink/copy logic for llama.cpp |
| `app/src/main/java/dev/homedroid/Routines.kt` (485 lines) | `Routines(context, ai)` — scheduled briefs, RSS/web/weather/phone/email sources, TTS `speak`, ntfy/Telegram, `/api/ai/{routines,briefs,speak}` (`Routines.kt:24-31, 325-344`) |
| `app/src/main/java/dev/homedroid/RoutinesCore.kt` (368 lines) | `Schedule`, `BriefingOptions`, `Source` parsing, XML/feed helpers |

### 2.2 Kotlin references outside dedicated files
- `app/src/main/java/dev/homedroid/Dashboard.kt`: `:33` `private val ai = Ai(ctx)`; `:40` `routines = Routines(ctx, ai)`; `:42` `mcp = Mcp(ctx, cfg, files, ai) { route(it) }`; `:54,56,71,76` start/stop; `:123` comment `/ai` direct link; `:235` `ai/routines|briefs|speak -> routines.handle`; `:236` `ai -> ai.handle`; `:510-513` core registration `id="ai"`, `port=AiCore.PORT`, `enabled=ai.cfg.enabled`, `state=running|stopped`; `:873-876` enable/disable branch; `:1209` `settings()` currently only `cameraEnabled`+`wolEnabled` (IR removed).
- `app/src/main/java/dev/homedroid/Services.kt:101-102` — `Ai.spec(ctx)?.let(::add)` adds supervisor daemon `ai-llama` (comment "llama.cpp is built for Android itself (LlamaRuntime)"). This is the **only** link from `Supervisor`/`SupervisorCore`/`ServerService` to AI; `SupervisorCore.kt` and `Supervisor.kt` have zero AI references.
- `app/src/main/java/dev/homedroid/SettingsActivity.kt:147-156, 285-291, 534-552` — local variable named `ai` is actually the **MCP** settings group (`settings_mcp*`, `McpCore.newToken()`); not the AI module, but UI group naming/copy mentions "AI assistants" (`settings_mcp_body`).
- `app/src/main/java/dev/homedroid/MainActivity.kt:128` action tile `R.string.home_ai` → `DashboardActivity.open(this,"ai")`; `:612` `iconFor("ai-llama") = Icon.Sparkle`; `:625` `serviceName("ai-llama") = R.string.service_ai`.
- `app/src/main/java/dev/homedroid/StatusWidget.kt:121` — `WidgetModel.CORE` maps `Ai.SERVICE` (`"ai-llama"`) → `"AI model"`; `WidgetModelTest.kt` asserts it.
- `app/src/main/java/dev/homedroid/FileBrowser.kt:69-70` — adds `FileRoot("aimodels", "AI models", Ai.dir(ctx))` when `AiConfig(ctx).enabled` (`.gguf` upload path).
- `app/src/main/java/dev/homedroid/PortForwardCore.kt:21-22` — `BUILTIN_PORTS` includes `8090` (`AiCore.PORT`) and `8091` (`AiCore.LOCAL_PORT`).
- `app/src/main/java/dev/homedroid/DashboardActivity.kt:19` — `pages` set includes `"ai"`.
- `app/src/main/java/dev/homedroid/DirectLinksCore.kt:5,8,16,19` — `TABS` includes `"ai"`; doc comment example `/ai`; `tabForPath("/ai")` documented/tested.
- `app/src/main/java/dev/homedroid/AppsActivity.kt:113` — "…camera and AI" subtitle.
- `app/src/main/java/dev/homedroid/Cluster.kt:324` — comment on streaming AI answers (generic chunked proxy logic, keep).
- `app/src/main/java/dev/homedroid/Mcp.kt:29, 36, 299-321` — **hard coupling**, see Step 3.
- `app/src/main/java/dev/homedroid/McpCore.kt:114-115, 175-222` — `openAiTools`, `agent(...)` loop (AI-agent logic inside MCP core).
- `app/src/main/java/dev/homedroid/ViewerAccessCore.kt:24-32` — read-only GET list does **not** include ai/camera (generic secret redaction at `:55+` is shared).
- `app/src/main/AndroidManifest.xml:44-47` — cleartext-traffic comment explicitly cites `llama.cpp on :8091`; `<queries> TTS_SERVICE` used by `Routines.kt` (and `CameraService.kt`). `usesCleartextTraffic="true"` is still needed for LAN/Ollama/feeds — keep attribute, update comment.
- `app/src/main/assets/resources.json:8` — `"ai": {"ram": "model size + 0.3–1 GB", ...}` — remove (enforced by `tests/resources.test.cjs`).
- `app/src/main/assets/llama-runtime.json` — **generated at release time** (`.gitignore:18`), produced by `native/build-llama.sh:122` and uploaded by `.github/workflows/llama.yml:38`; `.github/workflows/release.yml:53-56,92` builds & attaches `llama-runtime-*.tar.gz` release asset. `tests/release-docs.test.cjs:63` expects that release asset in its fixture; `tests/module-hardening.test.cjs:180-182` asserts `THIRD_PARTY.md` lists `llama.cpp` MIT. `native/build-all.sh` calls `build-llama.sh`.
- `THIRD_PARTY.md` — llama.cpp license entry (and MIT note).

### 2.3 `dashboard.html` (HEAD line numbers)
- CSS `:407-418` `.ai-chat`, `.ai-log`, `.ai-msg*`, `.ai-input`, `.ai-row` — **`.ai-row` is reused** by settings (`:1521`), routines (`:1411,1419`), MCP agent (`:6643,6786,6806,6815`); `.ai-msg` also used by MCP agent chat (`:9192-9200`) and briefs. `:588-595` responsive rules for `#aiModel`, `#aiWhere`, `#aiCatalog`, `#rtBriefs`; `:1002` `.ai-msg.note` (MCP agent notes).
- HTML `:1304` nav `data-tab="ai"`; `:1402-1472` `data-view="ai"` page: chat (`#aiLog`, `#aiForm`, `#aiText`, `#aiModel`, `#aiWhere`, `#aiSend`), Routines (`#rtList`, `#rtBriefs`, `#rtSettings`, `#rtSettingsBox`), "On this phone" (`#aiLocalStatus`, `#aiRunForm`, `#aiDownload`, `#aiCatalog`, `#aiUrlForm`), "Cloud services" (`#aiProviders`, `#aiAddForm`, `#aiFallback`), "Use from other apps" (`#aiConnect`, `#aiRuntimePick`).
- `DASH_ROWS` copy `:1892-3105` — `[1946]` `'AI'`, `[1988]` AI page subtitle, `[1989]` `'Model'`, `[1992]` `'Routines'`, `[1994]` routine description, `[1995]` `'Briefs'`, `[1997]` email/push settings, `[2011-2019]` local model labels + llama.cpp/hint, `[2028]` `'Cloud services'`, `[2034]` `'Use from other apps'`, `[2266]` briefing options + `[2280-2287]` option labels, `[2263]` `'Download a model…'`, `[2309]` `'AI · model on this phone'` (logs), `[2626]` `'AI models'` (Files root), `[2696]` MCP agent prompt hint, `[2773]` `'Model list updated'`, `[2804]` `'Benchmark'`, `[2810]` `'On this phone: nothing leaves it'`, `[2816]` `'News feed'`. Four locales.
- JS `:6503-6860` **whole AI + Routines + Briefing options section**:
  - `:6505-6580` `aiState`, `aiLoad`, `aiSave`, `md()`, `msgHtml`, `drawChat`, `aiSend`, `#aiForm`/`#aiText`/`#aiModel` handlers, `aiWhere`, `FIT`/`fits`. **`md()` is called by MCP agent `mcpMsgHtml` (:9194-9199) — must be preserved/relocated if MCP stays.**
  - `:6584-6698` `renderAi`, `renderAiCloud`, `#aiRunForm`/`#aiUrlForm`/`#aiAddForm`/`#aiFallback`/`#aiRuntimePick` handlers.
  - `:6700-6860` `rt` state, `SOURCE`, `when`, `fmtTime`, `renderRoutines`, `phoneName` (**also used by `editRoutine` only**), `#rtSettings`, `TEMPLATES` (morning brief/inbox/news/phone), `newRoutine`, `sourceRow`, `// ---- Briefing options` (`:6795-6813`), `editRoutine`. **`// ---- Briefing options` marker is sliced by `tests/briefing-options.test.cjs:11`**.
- `ACT` `:6862-7069`: `rtNew`, `rtEdit`, `rtRun`, `rtToggle`, `rtDelete`, `rtOpen`, `rtSpeak`, `rtDeleteBrief`, `rtClearBriefs`, `rtAddSource`, `rtDropSource`, `rtPlace`, `aiNew`, `aiEnable`, `aiRuntime`, `aiBenchmark`, `aiRuntimeFile`, `aiDownload`, `aiCancel`, `aiDelete`, `aiRefresh`, `aiRemoveProvider`, `aiShowKey`, `aiCopyKey`, `aiNewKey`.
- Routing/polling `:3652` `POLL.ai = 4000`; `:3698` `else if (tab === 'ai') await renderAi()`; `:3362` `case 'ai'` widget prefs; `:3849` icon map `['ai','sparkle']`; `:9134-9279` **MCP section** contains the agent chat that depends on AI endpoints (see Step 3); `:10439` unrelated "Join with a camera" QR copy (keep).

### 2.4 Phone string resources (6 catalogues)
`app/src/main/res/values/strings.xml`: `home_ai` (:80), `home_ai_body` (:81), `service_ai` (:162), `settings_all_modules_body` (:283, mentions AI & camera), `settings_mcp_body` (:289, "Let AI assistants…" — MCP, keep or reword), plus app descriptions mentioning AI generically (`apps_opencode_description` :589, `apps_bytestash_description` :595 — unrelated modules).

### 2.5 Docs/site/CI
`README.md` (26 hits), `README.ar.md`, `README.zh-TW.md`, `site/index.html`, `site/guides/ai/index.html` (whole AI guide), `site/guides/mcp/index.html`, `site/faq/index.html`, `site/pt-br/faq/index.html`, `site/ru/faq/index.html`, `site/compare/index.html`, `site/llms.txt`, `site/llms-full.txt`, `site/sitemap.xml` (`/guides/ai/`), `THIRD_PARTY.md`, `CHANGELOG.md`, `AGENTS.md:70,73` (supervisor policy mentions AI runtime / daemons), `docs/i18n.md:45,188,192` (Morning Briefing options, AI coverage), `docs/guides/mcp.md`, `docs/design/dashboard-critique.md`, `docs/SECURITY-REVIEW-0.9.0.md`, `docs/SECURITY-REVIEW-2.0.0-network.md`, `docs/releases/v0.9.*` through `v2.0.1`, `tools/marketing/guides.json`, `tools/marketing/capture-dashboard.mjs`, `capture-guides.mjs`, `social.html`, `site/media/guide-ai.webm`, `site/media/guide-mcp.webm`, `tools/marketing/optimize-media.py` (media lists), `.github/workflows/llama.yml`, `native/build-llama.sh`, `native/build-all.sh`, `.github/workflows/release.yml`, `.gitignore:16-18`, `.github/DISCUSSION_TEMPLATE/phones-benchmarks.yml`.

### 2.6 Tests
- JVM: `AiCoreTest.kt`, `LlamaBackendsCoreTest.kt`, `LlamaRuntimeTest.kt`, `RoutinesCoreTest.kt`, `McpCoreTest.kt` (contains `agent`/`openAiTools` tests — decide whether to remove those specific tests), `SecretStoreMigrationTest.kt` (documents AI settings migration), `DirectLinksCoreTest.kt:12-13,28,36-43` (TABS + `/ai` paths), `SupervisorCoreTest.kt:64-91` (uses `ai-llama` as a *generic* fixture Spec — **not coupled to Ai.kt**, can stay or be renamed), `WidgetModelTest.kt:17-18,30` (asserts `"AI model"` label for `ai-llama`), `ViewerAccessCoreTest.kt:39` (`"ai"`, `"ai/keys"`, `"ai/routines"` path list), `DiagnosticsCoreTest.kt:278`, `HttpFramingTest.kt:9,18,36`, `LocaleCoreTest.kt:92` (MCP-related).
- Node: `tests/briefing-options.test.cjs` (slices `// ---- Briefing options` + calls mock `ai/routines`), `tests/console-pages.test.cjs:65-69,152-159` (MCP agent, uses `F.aiModels`), `tests/dashboard-redesign.test.cjs:748,787-868,966-977` (`/ai` direct links + "the AI page says why models cannot run"), `tests/dashboard-mock.test.cjs:44-59,140,746-764`, `tests/dashboard-mock/{fixtures.cjs,server.cjs,extras.cjs,shots.cjs,visual-check.cjs}`, `tests/dashboard-prefs.test.cjs:206` (MCP), `tests/mobile-dashboard.test.cjs:71`, `tests/module-hardening.test.cjs:180-182`, `tests/notice-secrets.test.cjs:3`, `tests/release-docs.test.cjs:63`, `tests/viewer-access.test.cjs:48` (`'ai'` in viewer attempt list), `tests/ytptube-opencode.test.cjs:67` (opencode description mentions AI provider), `tests/dashboard-i18n.test.cjs`, `tests/CLUSTER-AI.md`.

- **Step 2 status:** [DONE]

## Step 3: Hard couplings & shared infrastructure

### H-1 (FACT) Desktop webcam ↔ IPCam — exclusive camera ownership + shared permissions/copy
`DesktopWebcamService.kt:35-43` defines `CameraOwnership`, acquired by `CameraService.kt:254-258,296` (including standalone torch) and `DesktopWebcamService.kt:116`; errors reference "IPCam is using the camera; stop its live view, recording, monitoring and torch first" (`DesktopWebcamService.kt:116`) and "Desktop webcam is using the camera" (`CameraService.kt:256,296`). `MacroPadActivity.kt:420-433` says "Stop IPCam capture before starting a desktop stream." `dashboard.html:1783-1784` / `DASH_ROWS` `[2239]` says the same. `AndroidManifest.xml` `CAMERA`, `FOREGROUND_SERVICE_CAMERA`, `uses-feature camera*`, `.DesktopWebcamService` must stay; `DisclosureCore.Kind.CAMERA` + `disclosure_camera_title/body` stay. Removing IPCam should simplify `CameraOwnership` to a single-consumer check and update those three messages. `DesktopCameraCore.kt`, `DesktopCameraControls.kt`, `DesktopLink.kt`, `desktop/*` are **Desktop webcam**, not IPCam.

### H-2 (FACT) MCP agent ↔ AI — constructor, endpoints, core loop, UI, helper
`Mcp.kt:36` takes `private val ai: Ai`; `Mcp.kt:139-155` `/api/mcp/agent`, `/agent/pending`, `/agent/approve`, `/agent/reject`; `Mcp.kt:299-321` `agent()` calls `ai.models()`, `ai.target(model)`, `ai.complete(...)`, passes `McpCore.openAiTools(tools)` and calls `McpCore.agent(...)`; `AGENT_PROMPT` at `Mcp.kt:360`. `dashboard.html` MCP section (`:9134-9279`) renders the agent chat, uses `md()` (defined in the AI section at `:6515`), `.ai-msg` CSS and `mcpx.models` from `aiRoute`/settings. `tests/console-pages.test.cjs:152-159`, `tests/dashboard-mock/extras.cjs:335-375`, `tests/dashboard-mock/fixtures.cjs:662`. **Decision required:** either remove the MCP agent entirely (also `McpCore.openAiTools`/`agent`, `McpCoreTest` agent tests, `settings_mcp_body` copy) or decouple `Ai` behind an interface. MCP core server (`McpCore.TOOLS`, `/mcp`, `/mcp/sse`) is otherwise independent and can stay.

### H-3 (FACT) Routines / morning briefing ⊆ AI
`Routines.kt:24` constructor takes `ai: Ai`; `RoutinesCore.kt` owns `BriefingOptions` and `Schedule`; all `/api/ai/routines*`, `/api/ai/briefs`, `/api/ai/speak` are dispatched through the `ai` segment in `Dashboard.kt:235`. `dashboard.html` `TEMPLATES.morning` (`:6769`) reads weather/RSS/email/phone, summarizes with the AI model, and reads aloud via TTS (`Routines.kt:455-481`). Nothing outside the AI page calls routines. `docs/i18n.md:45` and `tests/briefing-options.test.cjs` specifically cover "Briefing options". TTS `<queries>` and `R.string.service_ai` become dead once both IPCam and Routines go.

### H-4 (FACT) Shared CSS / JS / test markers that must NOT be deleted
- `.ipcam-stack`, `.ipcam-actions`, `.ipcam-title`, `.ai-row`, `.ai-msg` classes are used by unrelated pages (settings, update box, MCP, network, databases, routine form). `.ipcam-title` in `dashboard.html:11868,11886` etc.
- `syncCameraNavigation` also handles WOL/IR nav and sets `connectionSettings` used by `:3122-3123,6330`; `stopListening()` also called from `route`, `showLogin`, `refresh`, cluster change (`:3663,3723,6328`).
- `// ---- IPCam and settings` is the end-marker for 5 test files; `// ---- Briefing options` is sliced by `briefing-options.test.cjs`. Preserve markers or update the slices together.
- `AGENTS.md:9` requires preserving `// ---- ...` markers and `ACT.updateMod` / `ACT.checkModUpdates`–`ACT.updateAllMods` boundaries.

### H-5 (FACT) Cluster / resource parity
`Cluster.proxy` (`Cluster.kt:303-325`) forwards arbitrary `/api/nodes/<id>/...` including `camera` and `ai` ("All cameras" wall uses `api('camera', {at})`, `api('camera/live/frame?after=…')`, `api('camera/photo')` on peer phones; `dashboard.html:12155-12261`). `Dashboard.modules()` enumerates core IDs parsed by `tests/resources.test.cjs` → removing `core.put` for camera/ai requires deleting their `resources.json` keys AND their RAM strings from `README.md` and `site/index.html`, plus mock `fixtures.cjs`/`server.cjs` routes (`/api/camera`, `/api/ai`) so `dashboard-mock.test.cjs` matches.

### H-6 (FACT) Files root + built-in ports + widget/service labels
`FileBrowser.kt:70` `aimodels` root is AI-only (also in `tests/dashboard-mock/fixtures.cjs:88` and `dashboard.html` `[2626]`). `PortForwardCore.BUILTIN_PORTS` (`8090`, `8091`) and its tests should drop those ports. `StatusWidget.kt:121` + `WidgetModelTest.kt` + `MainActivity.kt:612,625` + `R.string.service_ai` are AI-only.

### H-7 (INFERENCE) Recommended removal order
1. Sever hard couplings first: Desktop webcam `CameraOwnership` messages/permissions; MCP agent (remove or decouple from `Ai`); `syncCameraNavigation` WOL/IR; `md()` relocation if MCP agent stays.
2. Delete Kotlin feature classes, Config flags, Dashboard routes/core entries, `Services.kt:102`, `ServerService`/`MainActivity` hooks, Manifest service/permissions.
3. Delete `dashboard.html` sections/HTML/copy rows/nav/POLL/ACT handlers; **keep shared CSS classes and test slice markers**.
4. Update `resources.json`, strings.xml ×6, `DirectLinksCore`, `DashboardActivity`, mock fixtures/server/extras, and all `tests/*.test.cjs` + JVM tests.
5. Update site/README/docs, CI (`llama.yml`, `release.yml`, `native/build-llama.sh`, `.gitignore`, `THIRD_PARTY.md`).

- **Step 3 status:** [DONE]

## 6. Uncertainties
- Whether the Orchestrator intends to keep MCP's agent (requires a design decision: delete agent vs. inject an AI-provider interface). Evidence: `Mcp.kt:36,299-321`.
- Whether Desktop webcam / MacroPads are in scope for removal too; IPCam removal alone leaves a camera-consumer feature. Evidence: `DesktopWebcamService.kt:35-43`, `MacroPadActivity.kt:420-433`.
- Historical `docs/releases/*` and `CHANGELOG.md` are release records; whether to edit them is a docs-policy decision, not a dependency.
- `app/src/main/assets/llama-runtime.json` is generated/ignored; its runtime files may exist under `native/.work/llama/` from local builds (not tracked).

## 7. Important Files
- `app/src/main/java/dev/homedroid/Dashboard.kt` — core module list, `/api/camera*`, `/api/ai*`, enable/disable, `settings()`.
- `app/src/main/java/dev/homedroid/CameraService.kt`, `CameraPreferences.kt`, `DesktopWebcamService.kt` — IPCam + shared `CameraOwnership`.
- `app/src/main/java/dev/homedroid/Ai.kt`, `Services.kt`, `Mcp.kt`, `McpCore.kt`, `Routines.kt` — AI daemon + hard couplings.
- `app/src/main/assets/dashboard.html` — single-file UI, copy table `DASH_ROWS`, slice markers.
- `app/src/main/assets/resources.json`, `tests/resources.test.cjs`, `tests/dashboard-mock/*` — parity checks and mock API.
- `app/src/main/AndroidManifest.xml`, `app/build.gradle.kts`, `.github/workflows/{llama,release}.yml` — native/build/CI surface.

## 8. Handoff
Status: COMPLETE (investigation only; no files modified outside this report)
Objective/problem: Full dependency map for removing IPCam ("camera") and AI ("ai") core features.
Evidence: `file:line` references throughout Steps 1–3 above.
Affected areas: Kotlin app services/UI/supervisor/permissions, single-file dashboard, Android resources ×6, catalog/mock/tests, docs/site/CI/native llama build.
Scope/decision boundary: Read-only; no implementation. Two decisions needed before implementation: (a) MCP agent fate, (b) whether Desktop webcam stays (it shares camera permission + `CameraOwnership` + copy).
Verification performed: `git grep` across all tracked files for camera/ipcam/webcam/rtsp/ai/llama/briefing/routine/mcp, per-file line-number cross-check, `git status`/`git diff` to distinguish concurrent IR-removal edits.
Remaining uncertainty: MCP agent disposition and docs-history policy (listed above).
Recommended next agent: **Architect** for the MCP-agent / Desktop-webcam boundary decision, then **Builder** for execution using this dependency list.
