# Family Home TV companion app

The companion app from [companion/](https://github.com/tylerhardy/family-home-tv/tree/main/companion), run by Home
Assistant. It listens on port 8765 with its own password login.

1. Set **parent_password** (8 characters or more) and, for the remote, **tv_ip**. Start the add-on.
2. The add-on makes two tokens once, in its config folder (`/addon_configs/<id>_family_home_tv/` on the host, or
   the File editor and Samba add-ons): `tv_token` for the TV and `ha_token` for Home Assistant's own sensors. Pair
   the TV from a computer with ADB: copy `tv_token` over, then
   `family/tools/companion-pair.sh http://<home assistant>:8765 ./tv_token`.
3. Open `http://<home assistant>:8765` on your phone. Put it behind HTTPS before using it away from home.

For the sensors and the Lock switch in Home Assistant itself, use `companion/home-assistant.yaml` with
`http://localhost:8765` as the address and `ha_token` as the token.
