# Parent guide

How the family launcher works from day to day, once it is installed ([install guide](README.md)). Everything
here is in the **Parent** tile on the TV, behind the PIN, and in the companion app if you run one.

## The first time

1. Open the **Parent** tile on Home and choose a PIN. The children shouldn't see you type it.
2. Open **App locks** and give each app one of three settings:
   - **PIN**: always asks for the PIN.
   - **Free**: opens without the PIN during free time, and asks outside it.
   - **Open**: never asks. Good for learning apps and music.
3. Set the **free time** hours: **Start earlier** and **Start later**, **End earlier** and **End later** move them.
   Free time is the same every day unless you give **Saturday and Sunday** their own hours.
4. Optionally, set a **Bedtime** and **Daily limits** (below).
5. Open **Input tiles** if you have a console, a PC or a game-streaming box on an HDMI input. Give each tile its
   input, and choose whether it needs the PIN. A tile set to nothing doesn't show on Home.

## Every day

- **Free time** starts and ends by itself. The TV warns on screen before it ends.
- **Free time now** grants free time on the spot, for 30 minutes to 2 hours: after chores, on a sick day.
- **Skip the next free time** cancels one day's, without changing the hours.
- **Backgrounds** (a tile on Home, no PIN, and in the Parent area): Home shows the theme's wallpapers or your own
  pictures, and how often yours change. Add or delete your pictures in the companion app's TV tab.
- **Lock TV now** puts everything behind the PIN, Always open apps and the inputs too, until you unlock it.
- **Bedtime** does the same every night, from the hours you set until morning, with warnings before it starts. Any
  PIN unlock from before bedtime ends when it starts. **Skip the next bedtime** lets one night run late, and
  **Friday and Saturday nights** can have later hours of their own. Over the last five minutes the screen dims a
  little more each minute (**Dim the screen before bedtime** turns that off).
- **Daily limits** give an app a number of minutes a day, counted while it is on screen. The TV warns before they
  run out; after that, the app asks for the PIN until midnight, even an Always open app. Typing the PIN lets it run on
  for that visit. An input tile (a console, say) can have a limit too, counted while that input is on screen. An app
  with a limit shows what is left on its Home tile, and **+15** and **+30** in the companion app give
  more for today only, which opens the app again if it was covered.
- **Ask a parent**: on the PIN screen, a child can press it instead of guessing, and picks why: homework done, chores
  done, to watch with a grown-up, or just asking. The request and the reason appear in the companion app, and you
  allow it from your phone. An Allow for some minutes lasts that long, through a trip back to Home, another app, or
  an update of the launcher; bedtime, a lock or restarting the TV still end it. An app that flashes up for a moment
  doesn't end a visit. With alerts set up (ntfy or Discord, see `companion/README.md`), your
  phone buzzes too, and again if someone types the wrong PIN too often. On Sunday evenings the same channel gets
  a summary of the week: screen time, the top apps and the busiest day. Screen time is time in apps and inputs;
  Home, the PIN screen, settings and the idle clock aren't counted.
  If the TV is on but the launcher stops reporting (a firmware update can turn it off), the same channel says so.
- **Home Assistant**, if you run it: the companion app's server can show what is on and today's screen time there, and
  lock the TV or grant free time from an automation (`companion/home-assistant.yaml`).

## Children's profiles

One set of rules for everyone is the default, and nothing changes until you add a child. Add one under
**Children** in the Parent area, or with **+ Add a child** in the companion app's Rules tab. Up to six children.

- **Each child has their own** app locks, bedtime hours, daily limits (with their own minutes used) and input
  PINs. A new child starts as a copy of the household's rules, so adding one never loosens anything; then change
  theirs. Pick whose rules you are changing with **Rules for** on the TV, or the names in the companion app's Rules tab.
- **Shared by everyone:** free time and Free time now, Lock TV now, whether bedtime is on, the skip and the
  dimming, the volume limit, the theme and the PIN.
- **Who's watching?** When the TV wakes after a standby as long as the relock time, it shows the children's names
  and **Everyone**. A child picks their own name; there is no PIN for it, so a child could pick a sibling's. A
  **Who's watching** tile on Home changes it later, and so does the companion app's Today tab.
- **Everyone, or nobody picked**, uses the household's rules: the ones you set with **Rules for: Everyone**.
- The companion app's **Activity** tab shows each child's screen time apart, the weekly summary lists it by child, and Ask
  a parent says which child is asking.

An app opened with the PIN stays open through a short standby, so a quick press of the power button doesn't lock
the film. After a longer one it asks again: **Relock after standby** sets how long.

Wrong PINs lock the keypad for 1 minute, then 2, then 4, then 5 minutes at a time.

## The companion app

The companion app does what the Parent tile does, from your phone, plus a few things only a phone can:

| Tab | What it has |
|---|---|
| Now | What is on the TV, a snapshot of the screen, Lock the TV, Free time now, and a message to the screen ("Dinner in 5 minutes") |
| Remote | A full remote, an input switch without the PIN, and a sleep timer that warns at 5 and 1 minutes |
| Rules | Free time, app locks, bedtime, daily limits (with today's minutes), input tiles, and the volume limit, which can change by time of day (say 50 from 6 AM and 60 from 5 PM; a lower limit turns the volume down, a higher one only lets it go higher unless its switch turns the volume to it at that time) |
| Activity | Screen time today by app, the last 7 days, and a log of what happened |
| TV | TV health, Restart (now, Sundays, or every night), the theme, Backgrounds (add your own pictures, delete them, set how often they change, and switch between the theme's wallpapers and yours; both sets are kept), Relock after standby, and when the TV last checked in |

On a phone, **Add to Home Screen** makes it an app icon.

## Updates

The companion app's TV tab, Versions, shows the version the TV runs and whether an update is waiting. Press **Update
the TV** there: the TV installs it the next time it is off or showing Home, so it never stops a show, and the log and
the alerts say when it's done. On the TV, Parent area, This TV does the same: the row reads **Update to** a newer
version when one is offered. Android asks on the TV the first time the launcher updates itself; after that it installs
without asking. Each update is checked against its checksum and the launcher's own signing key, so only a build
signed like the one installed goes on.

A paired TV gets updates from the companion app (whoever runs it puts them there with `family/tools/offer-update.sh`);
an unpaired one from this project's releases, only when you press Check for updates. The first time, the TV may say
the launcher isn't allowed to install apps: allow it once in Settings, Apps, Special app access, Install unknown apps,
or run `family/tools/setup.sh`, which does it.

## When something is off

- **Check TV health first.** Parent area, This TV, TV health lists what keeps the rules working and whether each part
  is on; the companion app's TV tab shows the same, and the alerts, if set up, say when something goes off. **Fix** turns the
  PIN gatekeeper, the Home button and show titles back on from the TV itself.
- **The PIN isn't asked any more.** A firmware update can turn the launcher's services off. Opening Home turns them
  back on, and so does Fix in TV health; if neither does, run `family/tools/check.sh --fix` from a computer (it
  needs ADB).
- **A show won't start, or plays with no sound** (Netflix stuck at 91 %, say). The TV's own audio service has wedged,
  which some TCL sets do after days without a restart; standby doesn't clear it. Restart the TV: Parent area, This
  TV, **Restart the TV**, or Restart in the companion app's TV tab. The launcher opens the TV's power menu and
  presses Restart for you; if it can't find the button, the menu stays open for the remote. **Weekly restart**
  (in both places, off at first) does it every Sunday at 3 AM while the TV is in standby, and puts it back in standby
  afterwards.
- **The companion app says the TV was last seen a while ago.** The TV is off, in deep standby, or off the network. The TV
  itself keeps working without the companion app.
- **Forgot the PIN.** In the companion app, TV tab, Parent PIN: type a new one twice and press Set the PIN. The TV
  must be on; it says on screen that the PIN changed, the companion app's log records it, and the alerts, if set up, tell
  every parent. The rules stay as they are. Without the companion app: from a computer with ADB, clear the launcher's data
  (`tools/tv.py 'pm clear com.gathin.tvhome'`) and run `family/tools/setup.sh` again, which turns its services back
  on. Then set a new PIN in the Parent tile. Clearing the data also forgets the rules and the pairing with the companion app, so set those again
  (`family/tools/companion-pair.sh`).
