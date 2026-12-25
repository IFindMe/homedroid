---
name: Homedroid main-v1
description: Work on the solo main-v1 branch of the Homedroid fork (branch model, sync, verification, emulator and release signing). Use for any main-v1 work, pushes, or "is the repo up to date" checks.
---

# Homedroid main-v1

`AGENTS.md` is the source of truth; this skill is the fast path for the fork's
branch model. Detailed notes: `.opencode/docs/main-v1.md`.

## Branch model (do not mix these up)

- `main` — tracks upstream only. Never commit solo work here. It should stay
  `0 ahead / 0 behind origin/main`.
- `main-v1` — all solo development (the 9 merged `feature/*` branches live here).
  This is the default branch to work on. Remote is the fork:
  `origin = https://github.com/IFindMe/homedroid.git`.
- Worktrees/branches created for a task are temporary: delete them when done
  (`git checkout main-v1 && git branch -d <name>`) unless the user says keep them.

## Sync check (before claiming "up to date")

```sh
git fetch --all --prune
git status -sb
git branch -vv
git log --oneline origin/main-v1..main-v1   # unpushed main-v1 commits
git log --oneline origin/main..main | wc -l # must be 0
git ls-remote --heads origin main main-v1
```

Push only the branch that is ahead: `git push origin main-v1`. Do not push
`main`. Merge conflicts on `main-v1` are resolved by the agent; keep
merge commits (`--no-ff`) when combining feature branches.

## Verify before pushing

```sh
node --test tests/*.test.cjs
source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug
```

Node tests need no third-party packages. First-time tools: `tools/setup-dev.sh`
(or `tools/setup-dev.sh --emulator` for the AVD). Report honestly: Node/JVM
tests do not cover `proot`, `Service` or `Activity` runtime behaviour.

## Emulator / release (summary)

- AVD `homedroid` (Android 34, x86_64), tools under `.tools/`. Start via the
  emulator binary from `tools/dev.sh` env; `adb forward tcp:8800 tcp:8800`
  reaches the dashboard. Dashboard password must be ≥12 chars. API POSTs need
  header `x-homedroid-request: 1` (or a Bearer password).
- Release signing comes from git-ignored `keystore.properties` (keystore at
  `~/homedroid-signing/release.jks`, outside the repo). Never commit the
  keystore or passwords. Bump `versionCode` in `app/build.gradle.kts` for
  in-place updates — same certificate, higher code. Debug fallback exists when
  `keystore.properties` is absent.

## Known state at main-v1 `39d73c2` (re-check before relying on it)

- Gitea fixed: drop to `git` user with `su-exec` (`mustNotRunAsRoot` crash loop).
- Termix: backend starts but nginx never listens under proot — left on the
  image's default entrypoint for real-device testing; do not hack around it
  in the catalog without evidence.
- Frigate: not emulator-tested (~6 GB image vs 4 GB free on the test disk);
  user tests on a real device.
