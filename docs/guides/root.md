# Root features

Extra features for phones rooted with Magisk, KernelSU or APatch. Everything is **off by default**.
Homedroid never roots a phone, never ships an `su` binary, and never runs `su` until you turn on
**Root features** (phone: Settings → Root; dashboard: System → Root). Turning it on makes your root
manager ask whether Homedroid may use root.

Each feature has its own switch. Turning a feature off undoes what it changed; turning the master
switch off undoes every feature first. Root features can only be changed on the phone itself or from
its own dashboard, never by another phone in a cluster.

| Feature | What it does | Undone by switching off |
| --- | --- | --- |
| Keep modules alive | Lifts Android 12+'s phantom process limit, adds Homedroid to the battery-optimization allowlist, allows background running and puts the app in the active standby bucket. The dashboard also shows the equivalent `adb` commands for phones without root. | Restores the recorded previous values |
| Hotspot routing | While the hotspot runs, routes its clients through the phone (forwarding, NAT, policy routing, DNS), so they reach the internet without any per-device setup. | Removes its chains and routing rules |
| CPU power profile | Sets a CPU governor the phone offers. | Restores the previous governors |
| Run modules with chroot (experimental) | Runs module daemons in a real chroot instead of proot: faster, but **modules then run as real root on the phone**. Modules that need System V IPC, the terminal and installs stay on proot. Container image daemons chroot into their unpacked image — that is how wg-easy gets the real root its WireGuard interface needs. A daemon whose chroot launch keeps failing falls back to proot. | Modules restart under proot |

## Notes

- Root commands run one at a time in one `su` session, so the root manager asks once.
- Features are re-applied when the server starts and whenever its services are reconciled.
- Chroot mode trades isolation for speed. While it is on, root runs programs from Homedroid's Alpine
  files, and anything that runs as Homedroid (any module, including ones still on proot,
  or the SSH user) can change those files. So with chroot mode on, **any compromised module or
  module can take over the whole phone**. Leave it off unless you trust everything you run and
  need the performance.
