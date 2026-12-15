# Companion: the companion app

A small web server and phone page for the family launcher. Parents change the TV's rules from a phone, see what is
on, answer "Ask a parent", send a message to the screen, and use a full remote. The TV keeps working when the server
is down: its own Parent area does everything the companion app does except the remote.

Python standard library only, plus the `openssl` command. `python:3-slim` runs it as is.

## Run it

With Docker, from this folder (the comments in `docker-compose.yml` have the two first-run steps):

```sh
openssl rand -hex 32 > tv_token
mkdir -p data && docker compose run --rm companion python3 /app/server.py --data /data --set-password
docker compose up -d
```

Or with Python 3.10 or later directly:

```sh
python3 server.py --data ./data --set-password     # the parent password, 8 characters or more
TV_TOKEN_FILE=./tv_token TV_IP=192.168.1.50 python3 server.py --data ./data --port 8765
```

Then pair the TV with the server: `TV_HOST=<tv ip> family/tools/companion-pair.sh <server url> <token file>` hands
the launcher the address and the token over ADB, so pair before you turn the TV's network debugging off (or run
`setup.sh` with `COMPANION_URL` and `COMPANION_TOKEN_FILE` to pair as its last step). The launcher picks it up
within a minute. Open the companion app, log in, and pair the remote from the Remote tab (the TV shows a code).

| Setting | What it does |
|---|---|
| `TV_TOKEN_FILE` or `TV_TOKEN` | The secret the TV sends on `/tv/`. Make one with `openssl rand -hex 32`. Without it, `/tv/` refuses everything. |
| `TV_IP` | The TV's address, for the remote and for turning it on. |
| `TV_MAC` | Optional: also sends Wake-on-LAN to turn on a TV in deep standby. |
| `TRUST_PROXY_AUTH=1` | No login of its own; see below. |
| `COOKIE_SECURE=1` | Marks the session cookie Secure. Set automatically behind a proxy that sends `X-Forwarded-Proto: https`. |
| `NTFY_URL`, `NTFY_TOKEN_FILE` | Optional phone alerts through [ntfy](https://ntfy.sh): the topic URL (pick a long random topic on ntfy.sh, or use your own server), and a file holding an access token if the server needs one. |
| `DISCORD_WEBHOOK_FILE` | Optional: the same alerts to a Discord channel, from a file holding its webhook URL. |
| `NOTIFY_EVENTS` | Which alerts: `ask` (a child pressed Ask a parent), `lockout` (too many wrong PINs), `weekly` (the summary below) and `silent` (the remote sees the screen on, but the launcher hasn't reported for 10 minutes, so the PIN may be off; needs `TV_IP` and a paired remote), `pin` (a new parent PIN was set from the companion app) `health` (the TV reports a protection newly off: the PIN gatekeeper, the Home button, show titles, the self-repair permission, the home screen or the PIN) and `update` (the TV reports a new launcher version). All seven by default. |
| `WEEKLY_SUMMARY` | When the weekly summary goes out, in the server's time zone (`TZ`): `sun 19:00` by default, or `off`. Screen time for the last seven days, the top apps, the busiest day and how often a child asked. `python3 server.py --data <dir> --summary` prints it. |
| `PAGE_URL` | The companion app's address, so an alert opens it. |
| `HA_TOKEN_FILE` | Optional: turns on the Home Assistant routes under `/ha/`, with a token of their own (`openssl rand -hex 32`). See below. |
| `PORT`, `BIND`, `DATA_DIR` | Where it listens and keeps its files. |

## Security model

Two kinds of caller, told apart by path:

- **The page and `/api/`**, for parents. The server asks for the parent password, stored as a scrypt hash, and keeps
  a session cookie (HttpOnly, SameSite=Lax) for 30 days. Wrong passwords lock the login for a growing time. A
  request from another site is refused. Until a password is set the page lets nobody in. Setting a new password logs
  out every phone.
- **`/tv/`**, for the launcher, with a bearer token. Only its SHA-256 is kept in memory. The app icons under
  `/tv/icons/` are public, so a phone can fetch them for its home screen.

Put it behind HTTPS before using it away from home. The password and the cookie cross the network on every request.

**`TRUST_PROXY_AUTH=1`** turns the login off for a server that sits behind forward authentication, such as Authelia
or oauth2-proxy. The proxy must then authenticate every request to `/` and `/api/`, and let `/tv/` through to the
server, which checks the token itself. The server takes the parent's name for the activity log from the
`Remote-User` header. Never set it on a server anyone can reach directly: every page request would be trusted.

## Home Assistant

`home-assistant.yaml` is a package to paste into Home Assistant's configuration: sensors for the app on screen,
the title and today's screen time; on/off sensors for the screen, Lock now, bedtime, free time and the connection;
a Lock switch; and `rest_command.family_tv` for automations (lock, unlock, free time for some minutes, end it, or a
message to the screen). Its comments have the three setup steps. Tested against Home Assistant 2026.12.

- `GET /ha/state` returns one flat object; `POST /ha/command` takes `{"action": ..., "minutes": ..., "text": ...}`.
  Both need `Authorization: Bearer <HA token>`. The TV's token doesn't work there, and the HA token works nowhere
  else.
- Behind a login proxy, let `/ha/` through as you do `/tv/`. A change made from Home Assistant shows in the activity
  log as "by Home Assistant".
- Bedtime and free time in `/ha/state` follow the hours as the server sees them, in its own time zone. Bedtime
  uses the hours of the child watching, if one picked their name, and `watching` names them.

**As a Home Assistant add-on:** add this repository under Settings, Add-ons, Add-on store, Repositories, and
install "Family Home TV companion app". Its documentation tab has the steps; it makes both tokens for you.

## Children's profiles

The settings document's `profiles` list holds each child's own copy of the rules a child can have apart:
`access`, `limits`, `limit_extra`, `bed_start`, `bed_end`, `bed_weekend`, and `pins` for the input tiles. The rest
of the document is the household's, used when nobody picked a name on the TV. The launcher reports who is watching
in its status (`profile`), each profile's minutes used today (`used_by`, with `_` for the household's), and marks
each "app" line in the activity log with the child's name; the weekly summary lists screen time by child. The
`profile` command (`/api/command`, value a child's id or `""`) sets who is watching from the companion app.

## Updates for the TV

The companion app can offer the TV a new launcher build, so updates need no computer by the TV.
`family/tools/offer-update.sh <MAJOR.MINOR.PATCH> <data folder>` builds that version and puts it in the data folder's
`update/` (`update.apk` and `update.json`, with its version and SHA-256). The TV tab's Versions card shows the
launcher the TV runs (reported from 1.3.1), the companion app's version, and whether a build is waiting; **Update the
TV** (`PUT /api/update-tv`) sends an `update` command, which the TV runs the next time it is off or showing Home. The
launcher also asks `/tv/update` once a day, and at once from Parent area, This TV. It fetches `/tv/update.apk` with its
bearer token and refuses a file whose checksum, signing key or version isn't the one offered. Android 12 and later
install it without a prompt once the launcher installed itself the previous time; the first self-update, and older
Android, show Android's prompt on the TV. The log records each request and each new version the TV reports, and the
`update` alert says when the TV updated. The build must be signed with the key the TV's launcher was installed with.
An unpaired launcher looks at this project's GitHub releases instead, only when a parent presses Check for updates.
Remove `update/` to withdraw an offer.

## Restart

The `restart` command (`/api/command`) restarts the TV: the launcher opens the TV's power menu and presses Restart, as
a parent would. `restart_weekly` in the settings does the same every Sunday between 3 and 4 AM (every night with `restart_nightly` as well, launcher 1.5.0), the TV's time, while
the screen is off and the TV has been up 12 hours or more; it goes back to standby afterwards. A restart the TV runs
itself logs a `restart` event. Both need launcher 1.4.0 or later; an older one answers "Unknown command".

## Backgrounds

The TV tab's Backgrounds section keeps the household's own pictures beside the theme's wallpapers. The page scales and
crops each picture to 1920x1080 and uploads it as a JPEG (`PUT /api/backgrounds`, 3 MB at most, 40 pictures);
`DELETE /api/backgrounds?id=` removes one. The settings hold the list (`backgrounds`), which set Home shows
(`background_source`, `look` for the theme or `mine`) and how often our pictures change (`background_minutes`). The TV
downloads new pictures from `/tv/backgrounds/<id>.jpg`, deletes ones no longer listed, and rebuilds Home. Switching
back to `look` deletes nothing. Needs launcher 1.5.0 or later; an older one keeps the theme's wallpapers.

## Files

- `server.py`: the server. Its docstring describes every route.
- `index.html`: the page.
- `atvremote.py`: the Android TV Remote protocol v2, the one the Google TV phone app uses. Message layouts follow
  the [androidtvremote2](https://github.com/tronikos/androidtvremote2) project.
- `icons/`: the home-screen icon and manifest.
- `home-assistant.yaml`: the Home Assistant package.
- `test_server.py`: `python3 -m unittest test_server`.
