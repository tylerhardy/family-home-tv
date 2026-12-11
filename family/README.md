# Family Home TV

![The Home screen on a TCL 85QM7K: a clock over the wallpaper, and the dock with a lock badge on each app that needs the PIN](art/home.jpg)

A family edition of the CleanYourTV launcher for Android TV and Google TV. The TV stays debloated and quiet, and
parents decide what opens when:

- **A parent PIN** in front of any app or HDMI input the parent locks. It is asked for wherever the app is opened
  from: Home, a remote's app button, voice, or Recents.
- **Free time:** chosen apps open without the PIN during set hours, with on-screen warnings before the time ends.
  "Free time now" grants it on the spot; one day's free time can be skipped.
- **Always-open apps**, which never need the PIN, and **Lock the TV now**, which puts everything behind it.
- **Bedtime:** every night, everything asks for the PIN until morning, the inputs too, with warnings before it
  starts. One night can be skipped.
- **Daily limits:** a number of minutes a day for any app. When they are used up, the app asks for the PIN, even
  an always-open one, with warnings before.
- **Input tiles** for consoles, a PC or game streaming, each opening one of the TV's inputs, with or without the
  PIN. Pick the input for each tile in the Parent area or in the companion app; a tile with none is hidden.
- **Ask a parent:** the PIN screen sends the request to the companion app, so a parent can allow it from a phone
  without typing the PIN in front of the children.
- **Children's profiles** (optional): each child's own app locks, bedtime hours, daily limits and screen time.
  The TV asks "Who's watching?" when it wakes; nobody picked keeps the household's rules.
- **A parent area** on the TV (the Parent tile, behind the PIN) and an optional **companion app** for a phone, with
  the same settings, what is on screen now, an activity log, screenshots, messages to the screen, a volume limit (all day or by time of
  day), a sleep timer and a full remote. The companion app is the `companion/` server, which the household runs itself, with
  optional phone alerts (ntfy or Discord), a weekly summary and Home Assistant.

Wrong PINs lock the pad for 1, 2, 4, then 5 minutes. An app unlocked with the PIN stays unlocked through a short
standby.

Tested on a TCL 85QM7K (Google TV, Android 12). The launcher's family parts use standard Android APIs except for
two TCL panels the remote's Menu and Input keys open, which it looks for first. Other sets should work; please
report what you find.

Day-to-day use, for parents: [GUIDE.md](GUIDE.md).

## What it changes on the TV

- The launcher becomes Home, with Google TV's launcher and setup wizard disabled (`family/lists/85qm7k-home.txt`).
- `family/lists/85qm7k-debloat.txt` disables TCL's and Google's preloads on the 85QM7K. On another set, use the
  matching list in `examples/` or none.
- Two accessibility services of its own: the **gatekeeper** (`FamilyGuardService`), which sees which app is in
  front and covers a locked one with the PIN pad, and upstream's Home key helper. They read the app and window
  names in front, never what is on screen, except for a screenshot a parent asks for from the companion app, and
  the buttons of the TV's own power menu when a parent asks for a restart (it presses Restart there).
- `WRITE_SECURE_SETTINGS`, granted over ADB, so the launcher can turn its own services back on.
- With the companion app: the `INTERNET` permission, for HTTPS to the household's own server and nowhere else. This
  is the one place it parts from upstream's offline launcher, so it is a separate project rather than part of
  CleanYourTV. Without a server, nothing reaches the network.

## Build

```sh
family/tools/build.sh        # Docker build with upstream's tests and lint; the APK lands in launcher/app/build/outputs
```

Without a household folder the build uses neutral defaults: no free-time hours, no preset apps, the TV's own time
zone, and only the Parent tile. All of these, and the input tiles, are set afterwards in the Parent area or on the
page, so the neutral build is enough. To bake your own defaults in instead:

1. Copy `launcher/app/src/familyDefaults/res/values/family.xml` to `family/household/res/values/family.xml` and
   fill it in: free and always-open apps, hours and zone, and which input each tile opens.
2. Optionally copy `family/theme/base.json` to `family/household/theme/config.json` for your dock order, labels and
   hidden apps.

`family/household/` is yours: keep it out of any public fork. Everything in it can also be changed later from the
Parent area or the companion app, and a value changed there survives updates.

## Install

New to ADB? `family/tools/guided-setup.sh` asks for what it needs, checks the connection, downloads the signed
release if you have no build of your own (checked against its SHA256SUMS), and runs the steps below. On a set
without a tested debloat list it installs the launcher and its services only.

Otherwise, on the TV: enable Developer options and Network debugging (ADB). Then, from this repo:

```sh
TV_HOST=<tv ip> family/tools/setup.sh
```

It installs the launcher, grants it `WRITE_SECURE_SETTINGS`, turns on its services, applies the two lists, makes
the launcher Home, and reads it all back with `family/tools/check.sh`. Set the PIN the first time you open the
Parent tile.

- **Re-join Wi-Fi in Settings before the first run.** A network saved during first-time setup belongs to the setup
  wizard, and `tools/disable.sh` refuses to disable it while it owns one. On Ethernet with Wi-Fi off, `setup.sh`
  passes `FORCE_SETUPWRAITH=1` itself.
- `TV_HOST=<tv ip> family/tools/check.sh --fix` puts back anything a firmware update undid.
- To close ADB again afterwards, turn off Network debugging. The launcher and the companion app, its remote included, keep
  working; `setup.sh`, `check.sh` and `restore-stock.sh` need it back on.

## The companion app

See `companion/README.md`: run the server, set the parent password, then hand the TV its address and token with
`TV_HOST=<tv ip> family/tools/companion-pair.sh <server url> <token file>`. Behind Authelia or similar, set
`TRUST_PROXY_AUTH=1` and let the proxy do the login. With Home Assistant, the add-on in `home-assistant/` runs the
page for you: add this repo under Settings, Add-ons, Add-on store, Repositories.

The companion app's TV tab saves the rules to a file and loads them back, for a new TV or after a reset.

## Turning it off

- **The gatekeeper alone** (the PIN stops being asked for), over ADB. Revoke the permission first: while the
  launcher holds it, Home turns the gatekeeper back on, as it does after a force stop or after it is switched off in
  Settings (which is behind the PIN).

  ```sh
  pm revoke com.gathin.tvhome android.permission.WRITE_SECURE_SETTINGS
  settings delete secure enabled_accessibility_services
  settings put secure accessibility_enabled 0
  ```
- **Everything:** `TV_HOST=<tv ip> family/tools/restore-stock.sh` puts the TV back as it shipped and uninstalls the
  launcher, with its PIN and settings. `--keep-launcher` keeps it installed.

## Credits

Built on [CleanYourTV](https://github.com/Gathin23/cleanyourtv) by Gathin (MIT). The companion app's remote speaks the Android
TV Remote protocol v2, with message layouts from [androidtvremote2](https://github.com/tronikos/androidtvremote2).
