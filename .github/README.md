<h1 align="center">Family Home TV</h1>

<p align="center">
  A clean, ad-free home screen for Android TV and Google TV, with a parent PIN, free-time hours<br>
  and an optional companion app for your phone. No subscription and no cloud account.
</p>

<p align="center">
  Part of <b>Family Home Screen</b>, with <a href="https://github.com/tylerhardy/family-home-pc">Family Home PC</a> for the kids' Windows PCs.
</p>

<p align="center">
  <a href="https://github.com/tylerhardy/family-home-tv/releases/latest">Download</a> ·
  <a href="https://github.com/tylerhardy/family-home-tv/blob/main/family/README.md">Install guide</a> ·
  <a href="https://github.com/tylerhardy/family-home-tv/blob/main/family/GUIDE.md">Parent guide</a> ·
  <a href="https://github.com/tylerhardy/family-home-tv/blob/main/companion/README.md">Companion app</a>
</p>

<p align="center">
  <img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/home.jpg" width="820" alt="The Home screen on a TCL 85QM7K: a clock over the wallpaper, and the dock with a lock badge on each app that needs the PIN">
</p>

## What it does

- **A parent PIN in front of any app or HDMI input.** It is asked for wherever the app is opened from: Home, an app
  button on the remote, voice, or Recents.
- **Free time.** Chosen apps open without the PIN during set hours, with on-screen warnings before the time ends.
  Grant extra time on the spot, or skip a day.
- **Always-open apps** that never ask, and **Lock the TV now**, which puts everything behind the PIN.
- **Bedtime.** Every night, everything asks for the PIN until morning, the game consoles too. Weekend nights and
  weekend free time can have their own hours.
- **Daily limits** per app: an hour of YouTube a day, say. The tile shows what is left; when it is used up, the app
  asks for the PIN, and a parent can give 15 or 30 more minutes from the phone. Game consoles on an input can have
  a limit of their own.
- **Input tiles** for a console, a PC or game streaming, each with or without the PIN.
- **Children's profiles** (optional): each child has their own app locks, bedtime, daily limits and screen-time
  report. The TV asks "Who's watching?" when it wakes, without a PIN; with no children added, it is one set of
  rules for everyone.
- **Ask a parent.** A child on the PIN screen can send a request, with a reason, to your phone, and you allow it from there
  without typing the PIN in front of them. Alerts arrive through [ntfy](https://ntfy.sh) or Discord, with a
  weekly summary of screen time on Sunday evenings.
- **Restart the TV** from the Parent area or your phone when a show won't start, or every Sunday night on its own.
- **Home Assistant** (optional): sensors for what is on and today's screen time, a Lock switch, and free time or a
  message to the screen from an automation. The companion app also installs as a Home Assistant add-on.
- **A companion app for your phone** (optional, self-hosted): what is on now, the rules, a week of screen time,
  messages to the screen, a volume limit that can change by time of day, a sleep timer and a full remote.
- **TV health.** The Parent area lists what keeps the rules working (the PIN gatekeeper, the Home button, show
  titles) and turns a part back on with Fix; the companion app shows the same and alerts when one goes off.
- **Updates from the TV.** Parent area, This TV, Check for updates, then Install on the TV's own prompt. The update
  comes from your companion app if you run one, or from this project's releases, checked against its checksum and
  signing key.

The TV keeps working when the companion app is down: its own Parent area, behind the PIN, does everything the companion app does
except the remote.

## On the TV

<table>
  <tr>
    <td width="50%"><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/tv/pin.jpg" alt="The PIN screen: the app's picture and name, why it is locked (bedtime ends tomorrow at 7:00 AM), a number pad, and Ask a parent"></td>
    <td width="50%"><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/tv/ask.jpg" alt="Ask a parent: four cards to say why, from homework done to just asking"></td>
  </tr>
  <tr>
    <td align="center">The PIN screen says why an app is locked</td><td align="center">Ask a parent, who answers from the phone</td>
  </tr>
  <tr>
    <td><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/tv/who.jpg" alt="Who's watching: a card with a picture for each child, and Everyone for the household's rules"></td>
    <td><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/tv/parent.jpg" alt="The Parent area: Lock TV now, free time now, children, app locks, free-time hours and bedtime, with a note on the selected row"></td>
  </tr>
  <tr>
    <td align="center">Who's watching, with each child's own rules</td><td align="center">The Parent area, behind the PIN</td>
  </tr>
  <tr>
    <td><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/tv/banner.jpg" alt="A message from the companion app, shown as a banner over Home: Dinner in 10 minutes. Time to find a stopping point!"></td>
    <td></td>
  </tr>
  <tr>
    <td align="center">A message from the phone, over whatever is on</td><td></td>
  </tr>
</table>

## The companion app

<table>
  <tr>
    <td width="16%"><picture><source media="(prefers-color-scheme: dark)" srcset="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/today-dark.png"><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/today-light.png" alt="Today: what is playing on the TV and who is watching, then Lock the TV, free time for 30 minutes to 2 hours, a message to the screen and a sleep timer, each on its own card"></picture></td>
    <td width="16%"><picture><source media="(prefers-color-scheme: dark)" srcset="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/remote-dark.png"><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/remote-light.png" alt="Remote: power, input, volume and channel keys, a volume slider and an input picker, a direction pad, back, home, keyboard and playback keys"></picture></td>
    <td width="16%"><picture><source media="(prefers-color-scheme: dark)" srcset="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/rules-dark.png"><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/rules-light.png" alt="Rules: each child with a picture, weekday and weekend free-time hours, and PIN, Free or Open for each app"></picture></td>
    <td width="16%"><picture><source media="(prefers-color-scheme: dark)" srcset="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/activity-dark.png"><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/activity-light.png" alt="Activity: screen time today by app, the last 7 days, and what happened"></picture></td>
    <td width="16%"><picture><source media="(prefers-color-scheme: dark)" srcset="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/tv-dark.png"><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/tv-light.png" alt="TV: TV health, with each protection on, and versions of the TV and the companion app, with Update the TV when a new build is offered"></picture></td>
    <td width="16%"><picture><source media="(prefers-color-scheme: dark)" srcset="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/ask-dark.png"><img src="https://github.com/tylerhardy/family-home-tv/raw/main/family/art/page/ask-light.png" alt="Ask a parent on the phone: a child asks for YouTube because their homework is done, and the parent answers Allow, for 15 minutes to 1 hour, Not now, or Later"></picture></td>
  </tr>
  <tr>
    <td align="center">Today</td><td align="center">Remote</td><td align="center">Rules</td><td align="center">Activity</td><td align="center">TV</td><td align="center">Ask a parent</td>
  </tr>
</table>

The companion app is a small Python server you run at home, on anything that runs Docker or Python: a NAS, a Raspberry Pi,
a home server. Nothing goes to anyone else's cloud. It has its own password login, or sits behind Authelia or
another single sign-on proxy.

## Get started

1. **Turn on Developer options and Network debugging (ADB) on the TV.** In Settings, System, About, press OK on
   *Android TV OS build* seven times until the TV says you are a developer. Then in Settings, System, Developer
   options, turn on *USB debugging* and *Network debugging* (some sets call it *ADB debugging* or *Wireless
   debugging*). Note the TV's address from Settings, Network & Internet. The first connection asks on the TV to
   allow debugging: tick *Always allow* and choose Allow.

   The scripts are Bash with Python 3, for Linux and macOS. On Windows, run them in WSL (Ubuntu from the Microsoft
   Store): clone this repository inside WSL, and the TV is reached over your home network as from any computer.
2. **Install** with `family/tools/guided-setup.sh`, which walks you through it, or `family/tools/setup.sh`: it installs the launcher, turns on its services, turns off the TV's ad
   home screen and reads it all back. Use the signed APK from [Releases](https://github.com/tylerhardy/family-home-tv/releases)
   or build your own. The [install guide](https://github.com/tylerhardy/family-home-tv/blob/main/family/README.md) has the details.
3. **Open the Parent tile** and set the PIN. Pick the apps, the hours and the input tiles there, or in the companion app.
4. **Optional: run the companion app** with Docker (`companion/docker-compose.yml`) and pair the TV to it.

Every change it makes on the TV can be undone: `family/tools/restore-stock.sh` puts the TV back as it shipped.

## Privacy

The launcher only talks to your own server, and only if you set one up; without it, nothing reaches the network
unless a parent presses Check for updates, which asks GitHub for this project's latest release.
It reads which app is in front and the title its player reports, never the picture, except for a snapshot a
parent asks for from the companion app. It has no analytics, ads or accounts of its own. The TV's own software is a
separate matter: the debloat list turns off the vendor's preloads, and a DNS blocker such as Pi-hole helps with
the rest.

## Status

Built and used daily on a TCL 85QM7K (Google TV, Android 12). It uses standard Android APIs, so other Android TV
and Google TV sets should work; please [open an issue](https://github.com/tylerhardy/family-home-tv/issues/new/choose)
with what you find, good or bad.

## Credits

A fork of [CleanYourTV](https://github.com/Gathin23/cleanyourtv) by Gathin, which does the debloating and the
launcher itself; its README is [here](https://github.com/tylerhardy/family-home-tv/blob/main/README.md). The companion app's remote speaks the Android TV Remote protocol v2, with
message layouts from [androidtvremote2](https://github.com/tronikos/androidtvremote2). MIT license.
