# Exploration Report — Dependency Map: Remove ssh / web (Caddy) / tunnel (cloudflared)

## TL;DR
- Branch `cleanup-module`, read-only investigation. Three core modules are declared in `Dashboard.kt` `CORE` and materialized in `Services.kt` `enabled()`; all three ship as bundled Go `lib*.so` daemons built by `native/build.sh`.
- **Hard coupling #1 (ssh → web terminal):** `sshd` always runs (even with SSH off) solely to serve the dashboard's browser terminal via `-terminal-listen` / `Terminal.kt` / `native/sshd/terminal.go` + xterm.js vendor assets. Removing sshd also removes the dashboard Terminal, SSH keys/sessions/history API (`SshAdmin.kt`), and shell history (`Paths.writeShellRc`).
- **Hard coupling #2 (web/Caddy → deploys, domains, firewall, port-forwarding, root ports):** static deploys run `caddy file-server`; deploy balancing writes `Caddyfile.d/*.caddy` and restarts `caddy`; Domains + request logs are wholly Caddy config/access-log; Firewall `"web"` scope compiles into Caddy matchers and is also the scope used by `PortForwards`; RootPorts maps port 80 → `cfg.webPort`.
- **Hard coupling #3 (tunnel):** no code depends on cloudflared itself; it is an independent optional daemon (token via `Config.tunnelToken` + `disabled.tunnel`), but docs/guides/setup copy and `Mcp.kt` `network_info` advertise it, and Caddy/Domains/Firewall copy references it.
- `apps.json` has **no** catalog entry with id `ssh`, `web`, or `tunnel`; `media-stack.sh` has **no** references. `resources.json` lines 3–5 hold the three core resource estimates.
- NOTE: Working tree was being edited concurrently by other agents (IR removal) during this investigation; line numbers are snapshots (~13:55 local), paths are stable. Re-check exact lines before editing.

## Step 1: SSH (`ssh` / `sshd` / SFTP / web terminal)

### Canonical declaration & daemon spec
- `app/src/main/java/dev/homedroid/Dashboard.kt` — `CORE` entry `Core("ssh", "SSH & SFTP", ..., Config.DEFAULT_SSH_PORT, "sshd")`; `modules()` overrides `port` with `cfg.sshPort`; `coreEnabled("ssh")`, `setCoreEnabled("ssh")`, `moduleAction` CORE dispatch; `VENDOR` xterm allowlist + `vendor()` handler.
- `app/src/main/java/dev/homedroid/Services.kt` (68–84) — **always adds** `Spec("sshd", ...)` regardless of `c.sshEnabled`: `-listen :<sshPort>` when enabled else `127.0.0.1:0`, `-hostkey`, `-authorized-keys`, `-home`, `LogStoreCore.sshdSessionLogArgs`, `-terminal-listen 127.0.0.1:${Terminal.port(c.sshPort)}`, `HOMEDROID_TERMINAL_TOKEN`.
- `app/src/main/java/dev/homedroid/Config.kt` — `sshEnabled` (pref `"ssh"`, default true), `sshPort` (pref `"ssh_port"`, `DEFAULT_SSH_PORT = 8022`), `validPort` excludes 8080/8800/8801, `memoryOnlyLogs` KDoc mentions SSH session logs.
- `app/src/main/java/dev/homedroid/Terminal.kt` — WebSocket-to-sshd loopback PTY relay (`port()` starts at 8023, `token`, `open()`, `relay()`); depends on `native/sshd/terminal.go`.
- `app/src/main/java/dev/homedroid/SshAdmin.kt` — entire dashboard API `/api/ssh/{keys,sessions,history}` (GET/POST/DELETE), key parsing/fingerprints, session log, phone + Alpine shell history.

### Native build & tooling
- `native/sshd/{main.go, sessions.go, terminal.go, go.mod, go.sum}` — custom Go SSH/SFTP/port-forward + web terminal daemon.
- `native/build.sh`, `native/prepare-go-sources.sh`, `native/security-check.sh`, `native/versions.env`, `native/go-security-deps.txt` (sshd lines), `.github/workflows/go-security.yml`, `.github/workflows/build.yml` (cache hash includes `native/sshd/**`), `tools/build-go-native.ps1` (sshd entry), `tools/bench.py` (SSH-based measurements, `SSH_PORT = 8022`), `THIRD_PARTY.md` (x/crypto, pty, sftp, xterm.js rows).
- `app/src/androidTest/java/dev/homedroid/CameraHardwareTest.kt` — `testNativeDaemonsAndSshDeadline()` starts `paths.exe("sshd")` and asserts `SSH-2.0-homedroid` banner.

### Kotlin functional references (beyond core declaration)
- `app/src/main/java/dev/homedroid/Paths.kt` — `hostKey`, `authorizedKeys`, `sessionLog`, `shellHistory`, `shellRc`, `writeShellRc()` (history hook + `alpine`/`torrent`/`tailscale` aliases), `ensure()` creates dirs/authorized_keys, `TOOLS` includes `"sshd"`.
- `app/src/main/java/dev/homedroid/Alpine.kt` — `bindHome` mounts SSH home at `/mnt/homedroid` (comments), `refreshShellRc()`.
- `app/src/main/java/dev/homedroid/LogStoreCore.kt` — `sshdSessionLogArgs`; `ServerService.kt` KDoc (92–93) + `applyLogStorage()` calls `Alpine.refreshShellRc()` and `reconcile()` to restart sshd on log-storage change.
- `app/src/main/java/dev/homedroid/Dashboard.kt` — `GET /api/terminal` (cluster-forwarded too), `seg[0] == "ssh" -> ssh.handle`, `settings()`/`saveSettings()` `sshPort`, `AuthSecurity.browserAllowed(..., terminal = true)`, `Http.kt` websocket idle timeout.
- `app/src/main/java/dev/homedroid/SettingsActivity.kt` — `ssh` SwitchRow, `sshPort` ListRow + `editSshPort()`, `settings_ssh_keys` row + `editKeys()`, `settings_terminal` row opening `DashboardActivity.open(this, "ssh")`, `bind()`, `DEFAULT_SSH`.
- `app/src/main/java/dev/homedroid/Deploys.kt` — `RESERVED_PORTS` includes 8022; `validate()` adds `Config(ctx).sshPort`; `PortForwardCore.BUILTIN_PORTS` includes 8022.
- `app/src/main/java/dev/homedroid/DashboardActivity.kt` (`pages` includes `"ssh"`), `DirectLinksCore.kt` (`TABS` includes `"ssh"`), `AppsActivity.kt` (copy line), `MainActivity.kt` (`iconFor`/`serviceName` `"sshd"`), `StatusWidget.kt` (`CORE["sshd"] = "SSH & SFTP"`), `Mcp.kt` (`network_info` reports `sshPort`; dot-file guard comment), `McpCore.kt` (`hiddenPath` for `.ssh/authorized_keys`), `FileBrowser.kt` (Home root label), `ViewerAccessCore.kt` (comments on terminals), `DiagnosticsCore.kt` (generic private-key redaction — keep), `AuthSecurityTest.kt` (tunnel bucket wording).

### Dashboard UI (`app/src/main/assets/dashboard.html`)
- Nav `<a title="Terminal & SSH" href="#ssh" data-tab="ssh">`; section `<section data-view="ssh">` (~1647–1690: terminal box, `termStart`/`termStop`/`termKind`, SSH keys form/list, sessions list, command history list).
- Settings form `settingsSshPort` field + hint; memory-logs hint mentions SSH restarts; `settingsConnections` string `"Dashboard: %1 · SSH: %2 · Web hosting: %3"`.
- Copy table (`// ---- Dashboard copy ----`): `Terminal & SSH`, `SSH & SFTP`, `SSH port`, `1024–65535. Changing this restarts SSH…`, `A shell on the phone…`, `SSH keys`, `On your computer: cat ~/.ssh/...`, `Home (SSH, web hosting in www)`, `It can no longer log in over SSH…`, `Spares the phone's storage… Changing this restarts SSH.`, `Dashboard on port 8800, SSH and SFTP on 8022…`, `Off: devices get the internet only… SSH`, `Ask about your phone… Restart sshd`, Termix app description.
- JS: `sshPort()` helper (~3123), `POLL.ssh`, `refresh()` fallback `else await renderSsh()`, `MODULE_GLYPHS` `['ssh','terminal']`, `openable` excludes `'ssh'`, `rows` excludes `'ssh'`, `// ---- Terminal & SSH ----` section (`term`, `loadXterm`, `termState`, `termStart`, `termStop`, `setSeg`, `renderSsh`, `$('#keyForm').onsubmit`), `ACT` entries `termStart`, `termStop`, `termKind`, `removeKey`, `clearSessions`, `clearHistory`, `route()` calls `if (term.ws) termStop()`, `termTheme()`/`retheme()`, widget `owner` map `{ssh:'sshd'}`, `widget` `services`/`reach` copy showing SSH port, `GUIDES` (tunnel/tailscale/vaultwarden) reference `sshPort()` and `ssh -p`, `dock` label rewrite `'Terminal & SSH' → 'Terminal'` (can drop).
- Vendor assets used **only** by terminal: `app/src/main/assets/vendor/{xterm.js, xterm.css, addon-fit.js, JetBrainsMono-Regular.woff2}` + `@font-face`/`.term-wrap` CSS.

### Resources, strings, docs, tests
- `app/src/main/assets/resources.json:3` `ssh` entry; `app/src/main/AndroidManifest.xml:126` service description mentions SSH.
- `app/src/main/res/values/strings.xml` (and `values-pt-rBR`, `values-ar`, `values-es`, `values-ru`, `values-zh-rTW`): `ssh`, `token`, `keys`, `home_no_services_body`, `service_ssh`, `settings_memory_logs_body`, `settings_ssh_port*`, `settings_web_body`, `settings_tunnel*`, `settings_ssh_keys*`, `settings_authorized_keys`, `settings_keys_*`, `settings_terminal*`, `settings_port_support`, `apps_termix_description`.
- Node tests: `tests/dashboard-redesign.test.cjs` (20–31 renderSsh/sshPort/GUIDES.tunnel, 175 moduleAvatar('ssh'), 346/366 vaultwarden guide), `tests/dashboard-mock.test.cjs` (140, 148–150, 167–173, 646, 1005), `tests/dashboard-mock/fixtures.cjs` (32 CORE, 87 root label, 127 settings, 131 core flag, 177–185 ssh fixture, 510 module port, 632 settings, 635 sshd logs), `tests/dashboard-mock/server.cjs` (21 TABS, 90–99 settings, 774–780 ssh API, 917–956 terminal WebSocket simulation), `tests/dashboard-mock/extras.cjs` (374–375 agent reply), `tests/dashboard-mock/visual-check.cjs` (33, 46, 58–65), `tests/dashboard-mock/shots.cjs` (31, 45), `tests/ipcam-dashboard.test.cjs` (97–101, 111, 233–253), `tests/mobile-dashboard.test.cjs` (71), `tests/viewer-access.test.cjs` (48–49), `tests/console-pages.test.cjs` (156), `tests/root-chroot.test.cjs` (163 checks `SshAdmin.kt`), `tests/log-storage.test.cjs` (4), `tests/job-progress.test.cjs` (ssh? unrelated "job" wording), `tests/gitea-stack.test.cjs` / `tests/termix-stack.test.cjs` (catalog app SSH env — unrelated to core ssh), `tests/dashboard-mock/README.md`.
- JVM tests: `app/src/test/java/dev/homedroid/{WidgetModelTest, LogStoreCoreTest, PathsCoreTest, SupervisorCoreTest, SupervisorTest, DirectLinksCoreTest, ViewerAccessCoreTest, McpCoreTest, DiagnosticsCoreTest, FirewallCoreTest, AppsTest, NetworkCoreTest, AuthSecurityTest, AlpineHomeBindTest}.kt`.
- Docs/site/tools: `README.md`, `README.ar.md`, `README.zh-TW.md`, `CHANGELOG.md`, `CONTRIBUTING.md`, `THIRD_PARTY.md`, `docs/architecture.svg`, `docs/i18n.md`, `docs/guides/{mail,mcp,root,vaultwarden}.md`, `docs/releases/*` (historical), `docs/SECURITY-REVIEW-*`, `.opencode/docs/ui-surfaces.md`, `site/index.html`, `site/faq/index.html`, `site/pt-br/{index,faq/index}.html`, `site/ru/{index,faq/index}.html`, `site/guides/{alpine-packages,files,index}/index.html`, `site/llms.txt`, `site/llms-full.txt`, `tools/{bench.py,build-go-native.ps1,marketing/capture-apk-video.mjs,marketing/capture-dashboard.mjs,marketing/capture-guides.mjs,marketing/guides.json}`, `desktop/src/ui.html`, `AGENTS.md`.

[DONE]

## Step 2: Web hosting (`web` / Caddy / `~/www` / Domains / request logs)

### Canonical declaration & daemon spec
- `app/src/main/java/dev/homedroid/Dashboard.kt` — `Core("web", "Web hosting", "Caddy web server for ~/www and deployed sites.", 8080, "caddy")`; `coreEnabled("web")`, `setCoreEnabled("web")`; `portForwards` reserved-port supplier includes `cfg.webPort`; `settings()` exposes `webPort`.
- `app/src/main/java/dev/homedroid/Services.kt` (85–91) — `if (c.webEnabled) add(Spec("caddy", CaddyConfigCore.launch(... p.exe("caddy"), "run", "--config", p.caddyfile.path, "--adapter", "caddyfile"), CaddyConfigCore.env(...)))`.
- `app/src/main/java/dev/homedroid/Config.kt` — `webEnabled` (pref `"web"`, default true), `webPort = 8080`, `validPort` excludes 8080.
- `app/src/main/java/dev/homedroid/CaddyConfigCore.kt` — entire object (admin Unix socket security, `default()` Caddyfile for `:8080` serving `$HOME/www`, `migrate()`, `launch()`, `env()`, `cliAddress()`).
- `app/src/main/java/dev/homedroid/Paths.kt` — `www`, `caddyfile`, `caddyAdminSocket`, `caddyDir`, `DEFAULT_INDEX` HTML; `ensure()` writes/migrates Caddyfile and `www/index.html`; `TOOLS` includes `"caddy"`.

### Dedicated feature modules (wholly Caddy-dependent)
- `app/src/main/java/dev/homedroid/Domains.kt` — `DomainsCore` (site/target/route validation, `caddyConfig()`, `ensureCaddyfile()`, `parseLog()`, `filterLogs()`, `pendingLoginBlock()`, `host()`) + `Domains` (`/api/domains`, `/api/domains/logs`, Caddy `reload`/`adapt` via `ProcessBuilder`, auth-gate scheduler, `syncGatesNow()`, `syncAuthGatesAsync()`). API dispatch in `Dashboard.kt:247`; started/stopped in `Dashboard.start()/stop()`; firewall callback `Firewall(ctx) { domains.apply() }`.
- `app/src/main/java/dev/homedroid/Dashboard.kt:1345,1348` — `syncDomainsNow()` / `syncDomainsAsync()` called by `ServerService.syncDomainsAndGate()` and `Dashboard` login flow (`:970`) and `AppsActivity.kt:575` via `ServerService.syncAuthGates()`.
- `app/src/main/java/dev/homedroid/ServerService.kt` — `syncDomainsAndGate()` (called in `startSupervisor()` and `reconcile()`; can skip apps pending login setup when Caddy config fails), `syncAuthGates()`; KDoc on log storage for Caddy reload.

### Hard-coupled deploy code (NOT just copy)
- `app/src/main/java/dev/homedroid/Deploys.kt:281-290` — `spec()` for `runtime == "static"` returns `Spec(d.service, listOf(paths.exe("caddy"), "file-server", "--root", root.path, "--listen", ":${d.port}"))`. Removing `lib*.so` caddy breaks **all static deployments** (dashboard.html:1613 describes Node.js, Python and static sites).
- `app/src/main/java/dev/homedroid/DeployCore.kt:260-315` — `Balance.parse()` validates `healthUri` for Caddyfile; `object Balancer` generates `Caddyfile.d/homedroid-balancer.caddy` reverse_proxy snippets and appends `import Caddyfile.d/*.caddy`.
- `app/src/main/java/dev/homedroid/DeployOps.kt:196-223` — `refreshBalancer()` writes `Balancer.SNIPPET`, patches Caddyfile, restarts `caddy` daemon; called from `ServerService.kt:254` (scheduler), `ServerService.kt:504`, `DeployOps.kt:288`. Deploy UI notice at `dashboard.html:5784` says "Needs Web hosting turned on … balancer is part of its Caddy server."

### Hard-coupled firewall / port-forwarding / root ports
- `app/src/main/java/dev/homedroid/Firewall.kt` — `SCOPES` includes `"web"`; `FirewallCore.caddyRules()` compiles web rules to Caddy matchers; `Firewall` constructor takes `onWebChange: () -> String?` (= `domains.apply()`) and rolls back rules on Caddy rejection.
- `app/src/main/java/dev/homedroid/PortForwardCore.kt` — `FIREWALL_SCOPE = "web"`, `BUILTIN_PORTS` includes 8080; `PortForwards.kt:86` authorizes forwarded visitors using `FirewallCore.allows(..., PortForwardCore.FIREWALL_SCOPE, ...)`.
- `app/src/main/java/dev/homedroid/RootPorts.kt:27-28` — `Targets(web = if (cfg.webEnabled) cfg.webPort else null, https = HTTPS_LISTEN_PORT.takeIf { cfg.webEnabled }, ...)`; `RootPortsCore.kt:24-28` documents `HTTPS_LISTEN_PORT = null` because `CaddyConfigCore` sets `auto_https off`; `dashboard.html` root-port copy lines 11053/11078/11247–11253 mention "web server"/"Port 80".
- `app/src/main/java/dev/homedroid/Mcp.kt:274` — `network_info` reports `webPort`; `McpCore.kt:100` tool description mentions folder `"www"`.
- `app/src/main/java/dev/homedroid/LoopbackTrustCore.kt` — comment mentions Caddy as loopback peer (keep core logic; update comment).
- `app/src/main/java/dev/homedroid/FileBrowser.kt:68` — Home root label `"Home (SSH, web hosting in www)"`.
- `app/src/main/java/dev/homedroid/StatusWidget.kt`, `MainActivity.kt` — `caddy` label/icon/string; `SettingsActivity.kt` — `web` SwitchRow, `settings_web_body`, `bind()`.
- `app/src/main/java/dev/homedroid/Ddns.kt:60-61` — **uses `DomainsCore.host()`** for zone/record validation; must preserve or relocate that pure helper if `Domains.kt` is deleted. `Ddns.kt:86` DuckDNS URL uses `domains=` param (unrelated).
- `app/src/main/java/dev/homedroid/Solver.kt:73`, `DirectShareNetworkCore.kt:16`, `RepeaterCore.kt:137`, `PortForwardCore.kt:18`, `PortForwards.kt:20`, `DirectLinksCore.kt:15`, `DashboardActivity.kt:161`, `AppsActivity.kt:113`, `Mail.kt:130,140`, `WakeOnLan.kt:60`, `RootRepeaterRoutingCore.kt:36` — comments/copy referring to tunnels or Caddy.

### Dashboard UI (`dashboard.html`)
- Tabs/sections: `#domains` (nav + `<section data-view="domains">` + `// ---- Domains ----` JS section + `domGuide` + `registerPage('domains', renderDomains, 0)`), `#request-logs` (nav + `<section data-view="request-logs">` + `// ---- Request logs ----` JS), `#firewall` Web sites scope (`FW_SCOPES`, `fwAllowLoopback`), `#deploys` balancer notice (`depBal`), `#settings` connections string `Web hosting: %3`.
- Console helpers section `// ---- Console helpers ----` includes `targetLabel`, `makeTarget`, `domainBody`, `verifyUrl`, `fwAllows`/`fwBody`, `loopbackBlocked`, `balanceBody`, etc.; `// ---- Console UI ----` similar.
- Copy table contains `Web hosting`, `Domains`, `Request logs`, `Cloudflare Tunnel <span>recommended</span>` guide, `Turn on the Tunnel and Web hosting modules`, `Traffic reaches the phone as plain HTTP…`, `Home (SSH, web hosting in www)`, `Web sites`, `<b>Dashboard</b> rules guard… Caddy serves (port 8080)`, `Who is visiting your sites… Web hosting has served`, `Needs Web hosting turned on` (inline), `Dashboard: %1 · SSH: %2 · Web hosting: %3`.
- `MODULE_GLYPHS` `['web','globe']`; `VIDEO_GUIDES.tunnel`; widget `owner` map `{web:'caddy'}` and `port: x.id === 'web' ? x.port : 0`; root-port widget copy (`web_off`, `http: 'Port 80 (web server)'`).
- `GUIDES.vaultwarden` Option C uses bundled Caddy CLI for loopback HTTPS test (depends on `caddy` binary still shipping).

### Native build, resources, strings, docs, tests
- `native/build.sh`, `native/prepare-go-sources.sh`, `native/security-check.sh`, `native/versions.env` (`CADDY_VERSION`), `native/go-security-deps.txt` (caddy lines), `native/patches/caddy-cel-v2.patch`, `.github/workflows/go-security.yml`, `tools/build-go-native.ps1` (caddy + patch), `tools/bench.py` (`"caddy": 8080`), `THIRD_PARTY.md` (Caddy row), `app/src/androidTest/java/dev/homedroid/CameraHardwareTest.kt` (`"caddy" to "version"`).
- `app/src/main/assets/resources.json:4` `web` entry.
- `app/src/main/res/values*/strings.xml`: `service_web`, `settings_web_body`, `settings_memory_logs_body`, `home_no_services_body`, `settings_port_support`, etc.
- Node tests: `tests/console-pages.test.cjs` (25–34, 42–48, 133–141, 149), `tests/dashboard-mock/extras.cjs` (174–342 domains/logs/firewall simulation, 374 caddy reply, 772 firewall seed), `tests/dashboard-mock/fixtures.cjs` (33 CORE, 87 root label, 131 core flag, 543 vaultwarden notice, 636 caddy access log, 752 root mapping), `tests/dashboard-mock/server.cjs` (21 TABS, 91, 136, 750), `tests/dashboard-mock.test.cjs` (46, 140, 162–165, 169), `tests/dashboard-redesign.test.cjs` (346, 355, 365), `tests/root-network.test.cjs` (52–60, 103, 133), `tests/dashboard-prefs.test.cjs` (206), `tests/job-progress.test.cjs` (105, 147–151 Caddy subject strings), `tests/log-storage.test.cjs` (4), `tests/viewer-access.test.cjs` (49, 54), `tests/ipcam-dashboard.test.cjs` (243), `tests/dashboard-mock/shots.cjs` (44), `tests/media-stack.test.cjs` (437 tunnel comment).
- JVM tests: `app/src/test/java/dev/homedroid/{CaddyConfigCoreTest, DomainsCoreTest, DeployCoreTest, FirewallCoreTest, RootPortsCoreTest, DiagnosticsCoreTest, JobsTest, SetsidTest, SupervisorCoreTest, PathsCoreTest, AppsTest, McpCoreTest, PortForwardCoreTest, LoopbackTrustCoreTest}.kt`.
- Docs/site/tools: `README*.md`, `CHANGELOG.md`, `CONTRIBUTING.md`, `THIRD_PARTY.md`, `docs/architecture.svg`, `docs/i18n.md`, `docs/guides/{deploy-hooks,vaultwarden}.md`, `docs/releases/*`, `docs/SECURITY-REVIEW-0.8.5.md`, `site/index.html`, `site/faq/index.html`, `site/pt-br/faq/index.html`, `site/ru/faq/index.html`, `site/guides/domains/index.html`, `site/llms-full.txt`, `tools/marketing/README.md`, `AGENTS.md`.

[DONE]

## Step 3: Cloudflare Tunnel (`tunnel` / `cloudflared`)

### Canonical declaration & daemon spec
- `app/src/main/java/dev/homedroid/Dashboard.kt` — `Core("tunnel", "Cloudflare Tunnel", "Publishes services on the internet, no port forwarding.", 0, "cloudflared")`; `coreEnabled("tunnel") = cfg.tunnelToken.isNotEmpty() && !cfg.isDisabled("tunnel")`; `setCoreEnabled("tunnel")` reads `token` from POST body, sets `cfg.tunnelToken`, `cfg.setDisabled("tunnel", !on)`.
- `app/src/main/java/dev/homedroid/Services.kt` (92–99) — `if (c.tunnelToken.isNotEmpty() && !c.isDisabled("tunnel")) add(Spec("cloudflared", listOf(p.exe("cloudflared"), "tunnel", "--no-autoupdate", "run"), mapOf("TUNNEL_TOKEN" to c.tunnelToken)))`.
- `app/src/main/java/dev/homedroid/Config.kt` — `tunnelToken` (encrypted secret `"tunnel_token"`); `isDisabled("tunnel")` pref.
- `app/src/main/java/dev/homedroid/Paths.kt:117` — `TOOLS` includes `"cloudflared"`.

### Kotlin & Android references
- `app/src/main/java/dev/homedroid/SettingsActivity.kt` — `tunnel` ListRow, `editTunnel()` token editor, `bind()` connected/off value.
- `app/src/main/java/dev/homedroid/MainActivity.kt:610,623`, `StatusWidget.kt:120` — `cloudflared` icon/label/string `service_cloudflare`.
- `app/src/main/java/dev/homedroid/Mcp.kt:276` — `network_info` reports `cloudflareTunnel` boolean; `McpCore.kt:108` tool description mentions Cloudflare Tunnel.
- `app/src/main/java/dev/homedroid/CaddyConfigCore.kt:40` / `Domains.kt:210` — Caddyfile comments on tunnel terminating TLS / trusted_proxies `X-Forwarded-For`.
- `app/src/main/java/dev/homedroid/LoopbackTrustCore.kt`, `Firewall.kt:139,157`, `Solver.kt:73`, `Mail.kt:130,140`, `WakeOnLan.kt:60`, `PortForwardCore.kt:18`, `PortForwards.kt:20`, `RepeaterCore.kt:137`, `DirectShareNetworkCore.kt:16`, `RootRepeaterRoutingCore.kt:36`, `DashboardActivity.kt:161`, `AppsActivity.kt:113`, `DiagnosticsCore.kt:61-63,120` (redacts `cloudflared tunnel run --token ***` and `tunnel <uuid> registered` — generic secret redaction, keep).
- `app/src/main/AndroidManifest.xml:126` — service description mentions tunnels.

### Dashboard UI (`dashboard.html`)
- `toggleMod()` special-case `if (on && x.id === 'tunnel')` token dialog + link to `data-act="guide" data-id="tunnel"`.
- `GUIDES.tunnel` (multi-step Cloudflare Zero Trust setup, `img: 'tunnel-on.png'`), `GUIDES.tailscale` last step mentions Cloudflare Tunnel, `GUIDES.vaultwarden` Option A + tunnel token guidance, `domGuide()` "Cloudflare Tunnel recommended", `domVerifyDialog`, DDNS notice, Firewall loopback warning, Port forwarding copy, MCP hint, mail "receive_only" guide, `MODULE_GLYPHS` `['tunnel','cloud']`, `VIDEO_GUIDES.tunnel`, widget owner map `{tunnel:'cloudflared'}`, copy table `Cloudflare Tunnel <span>recommended</span>`, `Turn on the Tunnel and Web hosting modules`, `In Cloudflare Zero Trust…`, `use a Cloudflare Tunnel under Domains`, `Remote access through Tailscale, Cloudflare Tunnel…`, `Plain http://… use Tailscale or a Cloudflare Tunnel that points at port 8800`, `Relay a port… Cloudflare Tunnel`, `Rules set to "This phone only"… Cloudflare Tunnel`, `The domain stops being served… tunnel hostname`, etc.
- Guides image asset `app/src/main/assets/guides/tunnel-on.png` (verify existence before removing).

### Native build, resources, strings, docs, tests
- `native/build.sh`, `native/prepare-go-sources.sh`, `native/security-check.sh`, `native/versions.env` (`CLOUDFLARED_VERSION`), `native/go-security-deps.txt` (cloudflared lines), `.github/workflows/go-security.yml`, `tools/build-go-native.ps1` (cloudflared entry), `THIRD_PARTY.md` (cloudflared row), `app/src/androidTest/java/dev/homedroid/CameraHardwareTest.kt` (`"cloudflared" to "--version"`).
- `app/src/main/assets/resources.json:5` `tunnel` entry. `app/src/main/assets/apps.json:638,1267` copy mentions Cloudflare Tunnel/Caddy (catalog app text, not core wiring).
- `app/src/main/res/values*/strings.xml`: `token`, `service_cloudflare`, `settings_tunnel_body`, `settings_tunnel_*`, `home_no_services_body`.
- Node tests: `tests/dashboard-mock/fixtures.cjs` (34 CORE, 131 core flag, 132 tunnelToken, 543 vaultwarden notice), `tests/dashboard-mock/server.cjs` (136 tunnel token on module enable), `tests/dashboard-redesign.test.cjs` (20–31 `GUIDES.tunnel` port, 355 Cloudflare Tunnel text), `tests/console-pages.test.cjs` (27, 31, 149), `tests/dashboard-mock/extras.cjs` (554–554 mail guide), `tests/media-stack.test.cjs` (437).
- JVM tests: `app/src/test/java/dev/homedroid/{DiagnosticsCoreTest, FirewallCoreTest, AuthSecurityTest, LoopbackTrustCoreTest, DomainsCoreTest, SecretEnvelopeTest}.kt` (mostly generic redaction/bucketing/secret-envelope fixtures).
- Docs/site/tools: `README*.md`, `CHANGELOG.md`, `THIRD_PARTY.md`, `docs/architecture.svg`, `docs/i18n.md`, `docs/guides/{deploy-hooks,mcp,media-automation,vaultwarden}.md`, `docs/releases/*`, `docs/SECURITY-REVIEW-{0.8.5,2.0.0-network}.md`, `site/index.html`, `site/llms.txt`, `site/llms-full.txt`, `site/faq/index.html`, `site/pt-br/faq/index.html`, `site/ru/faq/index.html`, `site/guides/{index,mail,mcp,remote-access,domains}/index.html`, `tools/build-go-native.ps1`, `tools/marketing/{capture-guides.mjs, guides.json}`, `.opencode/docs/ui-surfaces.md`, `.opencode/skills/homedroid-ui-refactor/SKILL.md`.

[DONE]

## Step 4: Hard couplings, distinguishing evidence, and safe removal order

### Hard couplings (FACT, source-backed)
1. **sshd is the browser terminal server.** `Services.kt:69-84` comment: *"sshd also serves the dashboard's terminal, so it runs even with SSH off: then it only listens on loopback, on a port picked by the system."* `Terminal.kt:15-17,49-50,77-80` relays browser WebSocket to `sshd`'s loopback terminal port using `HOMEDROID_TERMINAL_TOKEN`; `native/sshd/terminal.go` implements it. Removing sshd without replacing this breaks `#ssh` Terminal, `/api/terminal`, cluster `/api/nodes/*/terminal`, `xterm.js` vendor assets, `SshAdmin` sessions/history, and `Paths.writeShellRc` history hook.
2. **Static deployments require the `caddy` binary.** `Deploys.kt:281-290` uses `paths.exe("caddy") "file-server"` for `runtime == "static"`. Deploy balancing (`DeployCore.Balancer`, `DeployOps.refreshBalancer`) writes Caddyfile snippets and restarts the `caddy` daemon. So "remove Caddy" is **not** equivalent to "remove the `web` core toggle": static deploys and balanced deploys break unless they are removed or re-implemented with another server.
3. **Domains and request logs are Caddy features.** `Domains.kt` generates `Caddyfile.d/homedroid-domains.caddy`, calls `caddy reload`/`adapt`, and reads `logs/caddy-access.log`. `Ddns.kt` reuses only `DomainsCore.host()` — preserve that pure helper if Domains is deleted.
4. **Firewall `"web"` scope is implemented as Caddy config and doubles as the PortForwards authorization scope.** `Firewall.kt` `onWebChange = { domains.apply() }`, `FirewallCore.caddyRules()`, `PortForwardCore.FIREWALL_SCOPE = "web"`, `PortForwards.kt:86`. Removing Caddy requires deciding what happens to existing `"web"` rules and forwarded-port visitor checks.
5. **RootPorts port 80 mapping targets `cfg.webPort`.** `RootPorts.kt:27-28` and `RootPortsCore.HTTPS_LISTEN_PORT = null` (comment cites `CaddyConfigCore`). Removing `web` leaves the port-80 root redirect with no target.
6. **Startup gating depends on Domains/Caddy.** `ServerService.syncDomainsAndGate()` (called in `startSupervisor` and `reconcile`) calls `dashboard.syncDomainsNow()` and can skip starting apps with pending login setup; `Dashboard.kt:970`, `AppsActivity.kt:575` invoke `syncAuthGates()`/`syncDomainsAsync()`.
7. **Nothing depends on `cloudflared` as a library/service.** It is a standalone optional outbound daemon controlled solely by `Config.tunnelToken` + `disabled.tunnel`; other references are docs/copy/trust comments and `Mcp.kt` `network_info`.
8. **Port reservations / copy surfaces.** Removing ssh/web shifts reserved ports (`8022`, `8080`) in `Config.validPort`, `Deploys.RESERVED_PORTS`, `PortForwardCore.BUILTIN_PORTS`, `Terminal.port()` avoid-set, `dashboard-mock/extras.cjs PF_RESERVED`, `tests/ytptube-opencode.test.cjs`, `app/src/test/java/dev/homedroid/AppsTest.kt:248` (8080 reserved by Caddy), and localized copy in 6 `values*/strings.xml` + `dashboard.html` copy table.

### Non-couplings / false-positive traps (INFERENCE from source)
- `apps.json` has no core app with id `ssh`/`web`/`tunnel`; references there are catalog app descriptions (`qbittorrent`, `aria2`, `termix`, `gitea`, `vaultwarden`, `brightbean`) and are not daemon wiring. `media-stack.sh` has zero references.
- `native/sshd/main.go` mentioning Caddy (line 161 comment about `ssh -L` to Caddy admin API) is just a comment/example.
- `tests/gitea-stack.test.cjs`, `tests/termix-stack.test.cjs`, `tests/apps-test.kt` `DISABLE_SSH`/`termix` assertions concern catalog apps, not core sshd.
- Generic security logic worth **keeping** (update comments only): `LoopbackTrustCore`, `AuthSecurity` per-client bucket, `ViewerAccessCore`, `DiagnosticsCore` redaction of SSH private keys and cloudflared tokens, `SecretEnvelope`, `FirewallCore.parseIp`.

### Safe removal order note
Because of the couplings above, an ordering that avoids leaving dangling code/UI:
1. **Decide scope for Caddy dependents first** (Architect decision if static/balanced deploys, Domains, request logs, `"web"` firewall scope, port-80 redirect must be removed rather than re-homed). Do not delete the `caddy` native build until `Deploys.spec()` and `DeployOps.refreshBalancer()` no longer reference `paths.exe("caddy")` or the `caddy` daemon name.
2. **Remove `tunnel` first** (zero hard code dependents): `Dashboard.CORE`, `coreEnabled`/`setCoreEnabled`, `Services.enabled`, `Config.tunnelToken` + `disabled.tunnel`, `Paths.TOOLS`, `SettingsActivity` tunnel row/dialog, `MainActivity`/`StatusWidget`/strings, `native/build.sh` + `prepare-go-sources.sh` + `security-check.sh` + `versions.env` + `go-security-deps.txt` + `tools/build-go-native.ps1` + `THIRD_PARTY.md`, `resources.json`, mock fixtures/server, guides/copy/docs.
3. **Then `web` / Caddy** — remove dependents in reverse dependency order: Domains + request logs + `/api/domains*` + `syncDomainsAndGate`/`syncAuthGates` → `Firewall` `"web"` scope & `caddyRules` + `PortForwardCore.FIREWALL_SCOPE` replacement → `DeployCore.Balancer` + `DeployOps.refreshBalancer` + static deploy `spec()` (or replacement) → `RootPorts` web/https targets → `CaddyConfigCore` + `Paths` Caddyfile/www → `Services` caddy spec + `Config.webEnabled/webPort` + `Dashboard.CORE` + `SettingsActivity` web row + native Caddy build/patch/security deps.
4. **Then `ssh`** — remove `#ssh` page/exports/API first (`Dashboard` `/api/ssh/*`, `/api/terminal`, `SshAdmin`, `Terminal`, xterm vendor assets, `ACT` handlers, copy strings), then `Services.enabled` sshd spec, `Config.sshEnabled/sshPort`, `Paths` hostKey/authorizedKeys/sessionLog/shellHistory/shellRc, `LogStoreCore.sshdSessionLogArgs` + `ServerService.applyLogStorage` restart logic, `SettingsActivity` SSH rows/dialogs, `MainActivity`/`StatusWidget`/strings, `Deploys`/`PortForwardCore` port reservations, `DashboardActivity.pages`, `DirectLinksCore.TABS`; finally delete `native/sshd` + native build/security/CI references.
5. **Last:** sync `resources.json`, `THIRD_PARTY.md`, `README*.md`, `site/`, `docs/`, `CHANGELOG.md` (leave historical release notes intact), `dashboard-mock/*`, and localize/copy updates across all 6 `values*/strings.xml` and the `dashboard.html` copy table. Run `node --test tests/*.test.cjs` and `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug`.

### Status / verification / uncertainty
- Status: complete for the given questions (all three feature dependency lists + hard couplings + safe order).
- Verification: `rg` inventory across full repo, direct reads of `Services.kt`, `Dashboard.kt`, `Config.kt`, `Paths.kt`, `SettingsActivity.kt`, `Domains.kt`, `Firewall.kt`, `DeployOps.kt`, `DeployCore.kt`, `Deploys.kt`, `CaddyConfigCore.kt`, `RootPorts.kt`, `native/*`, `tests/*`, `dashboard.html`.
- Unknowns: exact intended replacement (if any) for static deploys, deploy balancing, Domains, `"web"` firewall rules, port-80 redirect, and browser terminal — these are product/Architect decisions, not deducible from source.
- Recommended next agent: **Architect** for the Caddy-dependent subsystem decisions before Builder removes code.

[DONE]
