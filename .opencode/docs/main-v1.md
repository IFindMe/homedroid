# main-v1 workflow

Reference for the solo fork workflow. `AGENTS.md` remains the source of truth.

## Branches

| Branch | Remote | Rule |
|---|---|---|
| `main` | `origin/main` (`8098b38`, upstream 2.0.2) | Upstream only. Never commit solo work. |
| `main-v1` | `origin/main-v1` | Solo development. All 9 `feature/*` branches merged here with `--no-ff`. |
| `feature/*` | fork | Short-lived module branches (see `homedroid-module` skill). |

Upstream is `sudiptacmd/homedroid`; the fork remote `origin` is
`IFindMe/homedroid`. The module skill fetches upstream `main` explicitly;
`main-v1` work does not need that unless rebasing onto a new upstream release.

## Sync / push checklist

```sh
git fetch --all --prune
git status -sb && git branch -vv
git log --oneline origin/main-v1..main-v1   # expect empty after a push
git log --oneline origin/main..main | wc -l # expect 0
git push origin main-v1                     # only when ahead
```

Temporary task branches (e.g. `cleanup`) are deleted when the task ends —
switch back to `main-v1` first, then `git branch -d <name>`.

## Verification matrix

| Change | Run |
|---|---|
| Any `dashboard.html`, `tests/`, `apps.json` | `node --test tests/*.test.cjs` |
| Kotlin / resources | `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug` |
| New/changed UI copy | above + `node --test tests/i18n.test.cjs` and `tests/dashboard-i18n.test.cjs` |
| Runtime (`proot`, services, Activities) | Emulator or physical phone — not covered by the suites above |

First-time environment: `tools/setup-dev.sh`; emulator AVD: `tools/setup-dev.sh --emulator`
(AVD `homedroid`, Android 34, x86_64, config in `.tools/avd/homedroid.ini`).

## Emulator recipe

1. Start the emulator from the `tools/dev.sh` environment
   (`emulator -avd homedroid -no-window -gpu swiftshader -accel on -memory 4096 -cores 4`).
2. Install the APK (`adb install -r app/build/outputs/apk/release/app-x86_64-release.apk`
   after `source tools/dev.sh && ./gradlew assembleRelease`).
3. `adb forward tcp:8800 tcp:8800` — dashboard at `http://127.0.0.1:8800`.
4. First run: set a dashboard password (≥12 chars). API writes need header
   `x-homedroid-request: 1` or a Bearer password; session cookie otherwise.
5. Module smoke test: install → open UI → first-run setup → restart module
   (data persists) → toggle off/on → update → uninstall, confirming sibling
   services keep their PIDs.

## Release signing

- Config: git-ignored `keystore.properties` (see `keystore.properties.example`).
- Keystore: `~/homedroid-signing/release.jks` (outside the repo). Never commit
  the keystore, `keystore.properties`, or any password.
- `app/build.gradle.kts`: `signingConfigs.release` from `keystore.properties`,
  falling back to debug signing when absent. `versionCode = 20020`,
  `versionName = "2.0.2"` at `39d73c2`.
- In-place updates require the **same certificate** and a **higher**
  `versionCode` — bump the code on every release build.

## Known state at `39d73c2` (re-check before relying on it)

- Gitea: fixed — `su-exec git` drop after setup (`mustNotRunAsRoot` crash loop).
- Termix: backend starts, nginx never listens under proot; left on the image
  default entrypoint for real-device testing.
- Frigate: untested on the emulator (~6 GB image, 4 GB free); real-device test pending.
- Verified on emulator (x86_64 release): RunWisp, ByteStash, Gramps, AFFiNE,
  Gitea (after fix) — HTTP 200.
