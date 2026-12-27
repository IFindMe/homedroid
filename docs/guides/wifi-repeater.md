# Hotspot

**Video:** [Watch the setup on the Homedroid website](https://homedroid.seltiv.com/guides/wifi-repeater/)

The phone can host its own Wi-Fi network with other devices joining it: a Wi-Fi Direct
group the phone creates while staying a client of its own Wi-Fi. On its own the network
only joins devices to the phone; carrying their traffic through it needs root (see
[Root features](root.md) — the **Hotspot without a proxy** feature).

## What you need

- Android 10 or newer and a phone with Wi-Fi Direct (almost all have it).
- The phone should be connected to Wi-Fi (or have mobile data). Most phones can host the
  group and stay connected to their own Wi-Fi at the same time. A few drop their Wi-Fi when
  the group starts; the page tells you which it is a few seconds after it starts.
- Permission: **Nearby devices** on Android 13 and newer, **Location** on older versions.
  Android requires this to create a Wi-Fi network. Homedroid does not use your location.
- The Homedroid server running. The hotspot starts and stops with it, and comes back
  after a restart.
- Root (Magisk, KernelSU or APatch) only to route the clients' traffic through the phone.

## Turn it on

In the dashboard: **Service Manager → Hotspot**. The first time,
Android needs the permission first; the dashboard can't ask for it, so grant it in
**Android settings → Apps → Homedroid → Permissions** and turn the switch on again.
The page shows the network name and the passphrase.

Settings (in the dashboard, or through the API below): the network name (it always begins with
`DIRECT-xy-`, which Android requires; the default is `DIRECT-hd-Homedroid`), the
passphrase (a random one is made for you) and the band (automatic, 2.4 GHz or 5 GHz).
**Share my VPN** (off by default): when on and routing is active, clients'
internet goes through a VPN on this phone instead of its normal connection — the way
hotspot tethering would bypass the VPN. If no VPN is active, clients use the normal
connection until one is turned on.

## Connect a device

1. Join the Wi-Fi network named on the page, with the passphrase, or scan its QR code (the
   code encodes `WIFI:T:WPA;S:<name>;P:<passphrase>;;`).
   If Android warns that the network has no internet, choose to stay connected.
2. To reach anything beyond the phone itself, turn on the **Hotspot without a proxy** root
   feature (Settings → Root features). Clients are then routed through the phone
   automatically — no per-device setup.

## What it shows

Connected devices, refreshed every few seconds.
It is in the dashboard (Service Manager → Hotspot) and `GET /api/repeater`.

## Honest limits

- **Root for traffic.** Without root, the network only joins devices to the phone. The
  routing feature needs a rooted phone and undoes itself when switched off.
- **Speed.** The phone's one Wi-Fi radio serves its own connection and the group. Expect a
  fraction of your line speed, and less with several devices. The 5 GHz band is faster
  when the phone's own Wi-Fi is also 5 GHz; some phones can run the group only on the
  same channel as their own connection.
- **Phones differ.** Some phones can't do both at once, limit the group to 2.4 GHz, or
  need Location turned on to create the network. Android may also close the group by
  itself (another app using Wi-Fi Direct, Wi-Fi turned off); Homedroid then tries again
  every few seconds, up to once a minute.
- **Battery and heat.** Keep the phone charging.
- **Security.** The Wi-Fi passphrase is the only access control: anyone who has it can join
  the network. With routing on, clients reach whatever the phone can reach, so only give
  the passphrase to people you trust.

## For scripts

`GET /api/repeater` returns the status. `POST /api/repeater` with `{"enabled": true}` turns it
on or off, and accepts `name`, `passphrase`, `band` (`auto`, `2.4`, `5`), `shareVpn` and
`"regenerate": true` for a new passphrase.
