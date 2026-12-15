"""The parent login and the TV token, against a real server on a free port: python3 -m unittest test_server"""
import http.client
import datetime as dt
import hashlib
import json
import re
import time
import http.server
import os
import tempfile
import threading
import unittest
import urllib.parse
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest import mock

import server


def start(trust=False):
    d = Path(tempfile.mkdtemp())
    server.Handler.store = server.Store(d / "state.json")
    server.Handler.asks = server.Asks()
    server.Handler.hub = server.Hub()
    server.Handler.activity = server.Activity(d / "activity.json")
    server.Handler.remote_dir = d / "remote"
    server.Handler.bg_dir = d / "backgrounds"
    server.Handler.token_sha = server.hashlib.sha256(b"tv-secret").hexdigest()
    server.Handler.auth = server.Auth(d, trust)
    httpd = ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    return httpd, d


PIN_2468 = "20000:AAECAwQFBgcICQoLDA0ODw==:h0MGIi0q5Yg6v8canuFhgJi3oz+VBM6j4iE3OcidUnU="   # pin_hash("2468", bytes(range(16)))


class Base(unittest.TestCase):
    trust = False

    def setUp(self):
        self.httpd, self.dir = start(self.trust)
        self.addCleanup(self.httpd.shutdown)

    def req(self, method, path, body=None, headers=None):
        c = http.client.HTTPConnection("127.0.0.1", self.httpd.server_port, timeout=5)
        h = {"Host": "tv.example"} | (headers or {})
        c.request(method, path, body=body, headers=h)
        r = c.getresponse()
        r.data = r.read()
        c.close()
        return r

    def login(self, pw):
        return self.req("POST", "/login", urllib.parse.urlencode({"password": pw}),
                        {"Content-Type": "application/x-www-form-urlencoded"})


class Login(Base):
    def test_no_password_refuses_everyone(self):
        self.assertEqual(self.req("GET", "/api/state").status, 401)
        self.assertEqual(self.req("GET", "/").status, 303)
        self.assertIn(b"--set-password", self.req("GET", "/login").data)
        self.assertEqual(self.login("anything").status, 200)          # the same page, no session
        self.assertIsNone(self.login("anything").getheader("Set-Cookie"))

    def test_login_then_logout(self):
        server.Auth(self.dir).set_password("correct horse")
        self.assertEqual(self.login("wrong one").status, 401)
        r = self.login("correct horse")
        self.assertEqual(r.status, 303)
        cookie = r.getheader("Set-Cookie")
        self.assertIn("HttpOnly", cookie)
        self.assertIn("SameSite=Lax", cookie)
        jar = {"Cookie": cookie.split(";")[0]}
        self.assertEqual(self.req("GET", "/api/state", headers=jar).status, 200)
        self.assertEqual(self.req("GET", "/", headers=jar).status, 200)
        self.assertEqual(self.req("POST", "/logout", headers=jar).status, 303)
        self.assertEqual(self.req("GET", "/api/state", headers=jar).status, 401)

    def test_session_survives_a_restart_and_a_new_password_ends_it(self):
        server.Auth(self.dir).set_password("correct horse")
        jar = {"Cookie": self.login("correct horse").getheader("Set-Cookie").split(";")[0]}
        server.Handler.auth = server.Auth(self.dir)                   # a restart reads the sessions back
        self.assertEqual(self.req("GET", "/api/state", headers=jar).status, 200)
        server.Handler.auth.set_password("battery staple")
        self.assertEqual(self.req("GET", "/api/state", headers=jar).status, 401)

    def test_remote_user_header_is_ignored(self):
        server.Auth(self.dir).set_password("correct horse")
        self.assertEqual(self.req("GET", "/api/state", headers={"Remote-User": "x"}).status, 401)

    def test_lockout(self):
        server.Auth(self.dir).set_password("correct horse")
        for _ in range(server.LOCK_AFTER):
            self.login("wrong one")
        r = self.login("correct horse")
        self.assertEqual(r.status, 401)
        self.assertIn(b"Too many tries", r.data)

    def test_cross_site_writes_refused(self):
        server.Auth(self.dir).set_password("correct horse")
        jar = {"Cookie": self.login("correct horse").getheader("Set-Cookie").split(";")[0]}
        evil = jar | {"Origin": "https://evil.example", "Content-Type": "application/json"}
        self.assertEqual(self.req("PUT", "/api/message", b'{"text":"hi"}', evil).status, 403)
        self.assertEqual(self.req("POST", "/logout", headers={"Origin": "https://evil.example"}).status, 403)

    def test_short_password_refused(self):
        with self.assertRaises(ValueError):
            server.Auth(self.dir).set_password("short")

    def test_secure_cookie_behind_https(self):
        server.Auth(self.dir).set_password("correct horse")
        r = self.req("POST", "/login", "password=correct+horse",
                     {"Content-Type": "application/x-www-form-urlencoded", "X-Forwarded-Proto": "https"})
        self.assertIn("Secure", r.getheader("Set-Cookie"))


class InputTiles(unittest.TestCase):
    def test_tiles_are_checked(self):
        ok = server.validate({"inputs": {"xbox": {"input": "HW15", "pin": True}, "pc": {"input": None}}})
        self.assertEqual({"xbox": {"input": "HW15", "pin": True}, "pc": {"input": None, "pin": False}}, ok["inputs"])
        self.assertIsNone(server.validate({})["inputs"])
        for bad in ({"tv": {"input": "HW1"}}, {"xbox": {"input": "../x y"}}, {"xbox": "HW15"}, ["xbox"]):
            with self.assertRaises(ValueError):
                server.validate({"inputs": bad})


class LimitsAndBedtime(unittest.TestCase):
    def test_limits_are_checked(self):
        self.assertEqual(server.validate({"limits": {"org.example.kids": 60}})["limits"], {"org.example.kids": 60})
        self.assertIsNone(server.validate({})["limits"])
        for bad in ({"org.example.kids": 0}, {"org.example.kids": 1441}, {"org.example.kids": "60"},
                    {"org.example.kids": True}, {"not a package": 60}, []):
            with self.assertRaises(ValueError):
                server.validate({"limits": bad})

    def test_bedtime_is_checked(self):
        v = server.validate({"bed_start": "20:30", "bed_end": "07:00", "bed_skip": "2026-12-05"})
        self.assertEqual((v["bed_on"], v["bed_start"], v["bed_end"], v["bed_skip"]), (True, "20:30", "07:00", "2026-12-05"))
        self.assertEqual(server.validate({})["bed_start"], server.validate({})["bed_end"])   # none set
        for bad in ({"bed_start": "8pm"}, {"bed_end": "25:00"}, {"bed_skip": "tonight"}):
            with self.assertRaises(ValueError):
                server.validate(bad)


class OldDocument(unittest.TestCase):
    def test_fields_added_later_read_as_defaults(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "state.json"
            path.write_text(json.dumps({"rev": 3, "updated": None, "by": None, "settings": {"locked": True},
                                        "tv": {"apps": [], "looks": [], "seen": None, "rev": None}}))
            st = server.Store(path)
            self.assertTrue(st.doc["settings"]["locked"])
            self.assertIsNone(st.doc["settings"]["limits"])
            self.assertEqual(st.doc["settings"]["bed_start"], "00:00")
            self.assertEqual(st.doc["settings"]["bed_off"], 0)

    def test_bed_off_takes_only_the_choices(self):
        base = server.validate({})
        self.assertEqual(base["bed_off"], 0)
        self.assertEqual(server.validate({"bed_off": 30})["bed_off"], 30)
        self.assertEqual(server.validate({"bed_off": None})["bed_off"], 0)
        for bad in (20, "30", True, -15):
            with self.assertRaises(ValueError):
                server.validate({"bed_off": bad})


class TrustProxyUsed(Base):
    trust = True

    def test_status_carries_todays_minutes(self):
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json"}
        body = json.dumps({"screen": True, "pkg": "org.example.kids", "label": "Kids",
                           "used": {"org.example.kids": 23, "bad pkg": 5, "org.example.other": -1}})
        self.assertEqual(self.req("PUT", "/tv/status", body, tv).status, 200)
        state = json.loads(self.req("GET", "/api/state").data)
        self.assertEqual(state["status"]["used"], {"org.example.kids": 23})

    def test_a_new_source_in_the_same_package_is_a_new_line(self):
        self.addCleanup(setattr, server.Handler, "status", None)
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json"}
        for label in ("Live TV or an input", "Xbox", "Xbox"):
            self.req("PUT", "/tv/status", json.dumps({"screen": True, "pkg": "com.tcl.tv", "label": label}), tv)
        log = json.loads(self.req("GET", "/api/activity").data)["events"]
        self.assertEqual([e["label"] for e in log if e["k"] == "app"], ["Live TV or an input", "Xbox"])

    def test_volume_by_time_of_day(self):
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json"}
        js = {"Content-Type": "application/json"}
        doc = json.loads(self.req("GET", "/api/state").data)
        st = dict(doc["settings"], volume_max=50,
                  volume_steps=[{"from": "17:00", "max": 60}, {"from": "06:00", "max": 50}])
        self.assertEqual(self.req("PUT", "/api/settings", json.dumps({"rev": doc["rev"], "settings": st}), js).status, 200)
        doc = json.loads(self.req("GET", "/api/state").data)
        self.assertEqual(doc["settings"]["volume_steps"], [{"from": "06:00", "max": 50}, {"from": "17:00", "max": 60}])
        # A launcher before 1.3.5 pushes its settings without the schedule: it stays.
        old = {k: v for k, v in doc["settings"].items() if k != "volume_steps"}
        self.assertEqual(self.req("PUT", "/tv/settings", json.dumps({"settings": old}), tv).status, 200)
        self.assertEqual(len(json.loads(self.req("GET", "/api/state").data)["settings"]["volume_steps"]), 2)
        log = json.loads(self.req("GET", "/api/activity").data)["events"]
        self.assertEqual([e["k"] for e in log if e["k"] == "volsteps"], ["volsteps"])
        for bad in ([{"from": "6:00", "max": 50}], [{"from": "06:00", "max": 0}], [{"from": "06:00", "max": 50}] * 2,
                    [{"from": f"0{i}:00", "max": 50} for i in range(7)], {"from": "06:00"},
                    [{"from": "06:00", "max": 50, "set": "yes"}]):
            with self.assertRaises(ValueError):
                server.validate({"volume_steps": bad})
        self.assertEqual(server.validate({})["volume_steps"], [])
        # "set" is kept only when true, so a schedule without it reads the same as before.
        self.assertEqual(server.validate({"volume_steps": [{"from": "17:00", "max": 60, "set": True},
                                                           {"from": "06:00", "max": 50, "set": False}]})["volume_steps"],
                         [{"from": "06:00", "max": 50}, {"from": "17:00", "max": 60, "set": True}])

    def test_versions_the_tv_and_the_page(self):
        self.addCleanup(setattr, server.Handler, "status", None)
        self.addCleanup(setattr, server.Handler, "update_dir", None)
        server.Handler.update_dir = Path(self.dir) / "update"
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json"}
        self.req("PUT", "/tv/status", json.dumps({"screen": True}), tv)          # a launcher older than 1.3.1
        state = json.loads(self.req("GET", "/api/state").data)
        self.assertEqual((state["status"]["version"], state["status"]["code"]), (None, None))
        self.assertEqual(state["versions"], {"page": server.PAGE_VERSION, "offer": None})
        for bad in ({"version": "../x", "code": "5"}, {"version": "1" * 50, "code": True}, {"version": 3, "code": -1}):
            self.req("PUT", "/tv/status", json.dumps({"screen": True} | bad), tv)
            st = json.loads(self.req("GET", "/api/state").data)["status"]
            self.assertEqual((st["version"], st["code"]), (None, None), bad)
        self.req("PUT", "/tv/status", json.dumps({"screen": True, "version": "1.3.1", "code": 110301}), tv)
        server.Handler.update_dir.mkdir()
        (server.Handler.update_dir / "update.apk").write_bytes(b"apk")
        (server.Handler.update_dir / "update.json").write_text(
            json.dumps({"name": "1.3.2", "code": 110302, "sha256": "a" * 64}))
        state = json.loads(self.req("GET", "/api/state").data)
        self.assertEqual((state["status"]["version"], state["status"]["code"]), ("1.3.1", 110301))
        self.assertEqual(state["versions"]["offer"], {"name": "1.3.2", "code": 110302})   # no sha256 or size here

    def test_update_the_tv_from_the_app(self):
        from unittest import mock
        self.addCleanup(setattr, server.Handler, "status", None)
        self.addCleanup(setattr, server.Handler, "update_dir", None)
        self.addCleanup(setattr, server.Handler, "tv_code", None)
        self.addCleanup(setattr, server.Handler, "update_asked", 0.0)
        self.addCleanup(setattr, server.Handler, "command", None)
        server.Handler.update_dir = Path(self.dir) / "update"
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json"}
        put = lambda: self.req("PUT", "/api/update-tv", "{}", {"Content-Type": "application/json"})
        self.assertEqual(put().status, 400)                                   # nothing offered
        server.Handler.update_dir.mkdir()
        (server.Handler.update_dir / "update.apk").write_bytes(b"apk")
        (server.Handler.update_dir / "update.json").write_text(
            json.dumps({"name": "1.3.2", "code": 110302, "sha256": "a" * 64}))
        self.req("PUT", "/tv/status", json.dumps({"screen": True}), tv)              # 1.3.0 reports no version
        self.assertIn("too old", json.loads(put().data)["error"])
        with mock.patch.object(server.Notifier, "send") as send:
            self.req("PUT", "/tv/status", json.dumps({"screen": True, "version": "1.3.1", "code": 110301}), tv)
            self.assertIn("too old", json.loads(put().data)["error"])            # 1.3.1 doesn't know the command
            server.FIRST_REMOTE_UPDATE = 110301
            self.addCleanup(setattr, server, "FIRST_REMOTE_UPDATE", 110302)
            r = put()
            self.assertEqual(r.status, 200)
            self.assertEqual(server.Handler.command["action"], "update")
            self.assertEqual(server.Handler.command["value"], "1.3.2")
            self.assertEqual(put().status, 400)                               # one request every 10 s
            self.req("PUT", "/tv/status", json.dumps({"screen": True, "version": "1.3.1", "code": 110301}), tv)
            send.assert_not_called()                                          # same version: no alert
            self.req("PUT", "/tv/status", json.dumps({"screen": True, "version": "1.3.2", "code": 110302}), tv)
            self.assertEqual([c.args[0] for c in send.call_args_list], ["update"])
        server.Handler.update_asked = 0.0
        self.assertEqual(put().status, 400)                                   # the TV already runs it
        log = json.loads(self.req("GET", "/api/activity").data)["events"]
        ups = [e for e in log if e.get("k") == "update"]
        self.assertEqual([(e.get("asked"), e.get("done")) for e in ups], [("1.3.2", None), (None, "1.3.2")])

    def test_a_snapshot_failure_keeps_the_whole_reason(self):
        self.addCleanup(setattr, server.Handler, "snap", None)
        sid = json.loads(self.req("PUT", "/api/snapshot", "{}", {"Content-Type": "application/json"}).data)["id"]
        # The launcher form-encodes the reason (URLEncoder: spaces become +); it once arrived as "The".
        r = self.req("PUT", f"/tv/snapshot?id={sid}&error=The+TV+screen+is+off", "",
                     {"Authorization": "Bearer tv-secret"})
        self.assertEqual(r.status, 200)
        self.assertEqual(server.Handler.snap["error"], "The TV screen is off")

    def test_page_version_matches_the_add_on(self):
        here = Path(__file__).resolve().parent.parent
        for cfg in (here / "home-assistant/family-home-tv/config.yaml",
                    here / "family/public/home-assistant/family-home-tv/config.yaml"):
            if cfg.is_file():
                m = re.search(r'^version: "([^"]+)"', cfg.read_text(), re.M)
                self.assertEqual(server.PAGE_VERSION, m.group(1), "bump PAGE_VERSION and the add-on together")
                return
        self.skipTest("no add-on config beside this checkout")


class Alerts(unittest.TestCase):
    """Discord and ntfy receive the same alert, in their own shapes; events not chosen send nothing."""

    def setUp(self):
        self.got = []
        test = self

        class Catch(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                test.got.append((self.path, self.headers.get("Authorization"), body))
                self.send_response(200)
                self.end_headers()

            def log_message(self, *a):
                pass

        self.catch = http.server.HTTPServer(("127.0.0.1", 0), Catch)
        threading.Thread(target=self.catch.serve_forever, daemon=True).start()
        self.addCleanup(self.catch.shutdown)
        self.base = f"http://127.0.0.1:{self.catch.server_port}"

    def wait(self, n):
        for _ in range(50):
            if len(self.got) >= n:
                return
            time.sleep(0.05)

    def test_discord_and_ntfy(self):
        n = server.Notifier(self.base + "/hook", self.base + "/kids-tv-topic", "tk", "https://tv.example")
        n.send("ask", "The TV is asking for a parent", "Netflix: allow it or not on the page.", 4, ("tv",))
        self.wait(2)
        by = {p: (auth, b) for p, auth, b in self.got}
        self.assertIn("**The TV is asking for a parent**", by["/hook"][1]["content"])
        self.assertEqual(by["/hook"][1]["allowed_mentions"], {"parse": []})
        auth, nt = by[""] if "" in by else by["/"]
        self.assertEqual(auth, "Bearer tk")
        self.assertEqual((nt["topic"], nt["priority"], nt["click"]), ("kids-tv-topic", 4, "https://tv.example"))

    def test_tv_lockout_and_ask_reach_the_phone(self):
        httpd, _ = start(False)
        self.addCleanup(httpd.shutdown)
        old = server.Handler.notifier
        server.Handler.notifier = server.Notifier(None, self.base + "/topic")
        self.addCleanup(setattr, server.Handler, "notifier", old)
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json", "Host": "tv.example"}
        c = http.client.HTTPConnection("127.0.0.1", httpd.server_port, timeout=5)
        c.request("PUT", "/tv/event", json.dumps({"kind": "lockout", "label": "Netflix", "minutes": 2}), tv)
        self.assertEqual(c.getresponse().read() and 200, 200)
        c.request("PUT", "/tv/ask", json.dumps({"id": "abcdef12", "pkg": "com.netflix.ninja", "label": "Netflix",
                                                "asked": True}), tv)
        c.getresponse().read()
        self.wait(2)
        titles = sorted(b["title"] for _, _, b in self.got)
        self.assertEqual(titles, ["The TV is asking for a parent", "Wrong PIN too often on the TV"])

    def test_health_alerts_once_per_part_newly_off_and_logs_both_ways(self):
        httpd, _ = start(False)
        self.addCleanup(httpd.shutdown)
        old = server.Handler.notifier
        server.Handler.notifier = server.Notifier(None, self.base + "/topic")
        self.addCleanup(setattr, server.Handler, "notifier", old)
        server.Handler.health_off = None
        self.addCleanup(setattr, server.Handler, "health_off", None)
        self.addCleanup(setattr, server.Handler, "status", server.Handler.status)
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json", "Host": "tv.example"}
        c = http.client.HTTPConnection("127.0.0.1", httpd.server_port, timeout=5)

        def report(health, pkg="org.example.kids"):
            c.request("PUT", "/tv/status", json.dumps({"screen": True, "pkg": pkg, "health": health}), tv)
            r = c.getresponse()
            r.read()
            self.assertEqual(r.status, 200)

        for h, pkg in ((["media", "nonsense"], "a.b"), (["media"], "a.c"), (["media", "gate"], "a.d"), ([], "a.e")):
            report(h, pkg)
        self.wait(2)
        texts = [b["message"] for _, _, b in self.got]
        self.assertEqual(len(texts), 2)   # media, then gate; unknown ids dropped; a repeat sends nothing
        self.assertIn("show titles", texts[0])
        self.assertIn("the PIN gatekeeper", texts[1])
        ev = [e for e in server.Handler.activity.events if e["k"] == "health"]
        self.assertEqual([e.get("off") or e.get("on") for e in ev], [["media"], ["gate"], ["gate", "media"]])
        self.assertEqual(server.Handler.status["health"], [])
        self.assertEqual(server.Handler.public_status(None)["health"], [])   # the page sees it
        self.assertEqual(server.health_from_log(server.Handler.activity.events), [])   # what a restart starts from
        self.assertEqual(server.health_from_log([{"k": "health", "off": ["gate", "media"]}, {"k": "health", "on": ["gate"]}]),
                         ["media"])
        self.assertIsNone(server.health_from_log([{"k": "app"}]))

    def test_test_alert_reports_each_channel(self):
        n = server.Notifier(self.base + "/hook", None, events=())   # a test goes out even with no events chosen
        self.assertEqual(n.test(), {"Discord": None})
        self.assertEqual(self.got[0][2]["content"].split("**")[1], "Test alert")
        bad = server.Notifier("http://127.0.0.1:9/nothing-listens")
        self.assertIn("could not reach it", bad.test()["Discord"])

    def test_events_not_chosen_are_quiet(self):
        n = server.Notifier(None, self.base + "/t", events=("ask",))
        n.send("lockout", "x", "y")
        time.sleep(0.3)
        self.assertEqual(self.got, [])
        self.assertEqual(server.Notifier().channels(), [])


class Weekly(unittest.TestCase):
    def ts(self, d, h, m=0):
        return dt.datetime(2026, 12, d, h, m).timestamp()

    def test_screen_time_splits_at_midnight_and_skips_the_idle_clock(self):
        ev = [{"t": self.ts(4, 23), "k": "app", "label": "Netflix"},
              {"t": self.ts(5, 0, 30), "k": "app", "label": "Clock (idle)"},
              {"t": self.ts(5, 1), "k": "off"}]
        days = server.screen_minutes(ev, self.ts(5, 12))
        self.assertAlmostEqual(days[dt.date(2026, 12, 4)]["Netflix"], 60)
        self.assertAlmostEqual(days[dt.date(2026, 12, 5)]["Netflix"], 30)
        title, text = server.weekly_summary(ev, self.ts(5, 19))
        self.assertIn("Screen time: 1 h 30 min", text)
        self.assertIn("Most: Netflix 1 h 30 min.", text)
        self.assertIn("Busiest day: Friday, 1 h 00 min.", text)
        self.assertIn("Asked a parent 0 times.", text)
        self.assertEqual(title, "TV this week (Nov 29 to Dec 5)")

    def test_home_and_the_pin_screen_are_not_screen_time(self):
        ev = [{"t": self.ts(5, 10), "k": "app", "label": "Home"},
              {"t": self.ts(5, 11), "k": "app", "label": "Netflix"},
              {"t": self.ts(5, 11, 20), "k": "app", "label": "PIN screen"},
              {"t": self.ts(5, 11, 30), "k": "app", "label": "Settings"},
              {"t": self.ts(5, 11, 40), "k": "off"}]
        _, text = server.weekly_summary(ev, self.ts(5, 19))
        self.assertIn("Screen time: 20 min", text)
        self.assertIn("Most: Netflix 20 min.", text)

    def test_last_app_runs_until_the_tv_went_quiet(self):
        ev = [{"t": self.ts(5, 10), "k": "app", "label": "Disney+"}, {"t": self.ts(5, 10, 5), "k": "asked"},
              {"t": self.ts(5, 10, 6), "k": "lockout"}]
        _, text = server.weekly_summary(ev, self.ts(5, 19), last_seen=self.ts(5, 10, 45))
        self.assertIn("Disney+ 45 min", text)
        self.assertIn("Asked a parent 1 time; wrong-PIN lockouts: 1.", text)

    def test_schedule(self):
        when = server.parse_when("Sunday 19:00")
        self.assertEqual(when, (6, 19, 0))
        self.assertIsNone(server.parse_when("off"))
        with self.assertRaises(ValueError):
            server.parse_when("someday 7pm")
        sun = dt.datetime(2026, 12, 6, 19, 0)
        self.assertTrue(server.summary_due(when, sun, None))
        self.assertFalse(server.summary_due(when, sun, "2026-12-06"))             # sent already
        self.assertFalse(server.summary_due(when, sun.replace(hour=18), None))    # too early
        self.assertFalse(server.summary_due(when, dt.datetime(2026, 12, 7, 19), None))   # Monday


class HomeAssistant(Base):
    def setUp(self):
        super().setUp()
        old = server.Handler.ha_sha
        server.Handler.ha_sha = hashlib.sha256(b"ha-secret").hexdigest()
        self.addCleanup(setattr, server.Handler, "ha_sha", old)
        self.ha = {"Authorization": "Bearer ha-secret", "Content-Type": "application/json"}

    def test_token_is_its_own(self):
        self.assertEqual(self.req("GET", "/ha/state").status, 401)
        self.assertEqual(self.req("GET", "/ha/state", headers={"Authorization": "Bearer tv-secret"}).status, 401)
        self.assertEqual(self.req("POST", "/ha/command", '{"action":"lock"}',
                                  {"Authorization": "Bearer tv-secret"}).status, 401)

    def test_state_and_commands(self):
        r = self.req("GET", "/ha/state", headers=self.ha)
        self.assertEqual(r.status, 200)
        st = json.loads(r.data)
        self.assertEqual((st["online"], st["locked"], st["free_time"], st["screen_time_today"]), (False, False, False, 0))
        self.assertEqual(self.req("POST", "/ha/command", '{"action":"lock"}', self.ha).status, 200)
        self.assertTrue(json.loads(self.req("GET", "/ha/state", headers=self.ha).data)["locked"])
        self.assertEqual(self.req("POST", "/ha/command", '{"action":"free_time","minutes":30}', self.ha).status, 200)
        st = json.loads(self.req("GET", "/ha/state", headers=self.ha).data)
        self.assertTrue(st["free_time"])
        self.assertTrue(st["free_time_until"].endswith("Z"))
        self.assertEqual(self.req("POST", "/ha/command", '{"action":"end_free_time"}', self.ha).status, 200)
        self.assertEqual(self.req("POST", "/ha/command", '{"action":"message","text":"Dinner!"}', self.ha).status, 200)
        for bad in ('{"action":"reboot"}', '{"action":"free_time","minutes":0}', '{"action":"message","text":""}', "[]"):
            self.assertEqual(self.req("POST", "/ha/command", bad, self.ha).status, 400, bad)
        log = json.loads((self.dir / "activity.json").read_text())
        self.assertIn({"on": True, "by": "Home Assistant"}, [{k: e.get(k) for k in ("on", "by")} for e in log if e["k"] == "lock"])

    def test_windows(self):
        at = lambda h, m=0, d=5: dt.datetime(2026, 12, d, h, m)
        self.assertTrue(server.in_window("20:30", "07:00", True, None, at(23)))
        self.assertTrue(server.in_window("20:30", "07:00", True, None, at(6, 59)))
        self.assertFalse(server.in_window("20:30", "07:00", True, None, at(7)))
        self.assertFalse(server.in_window("20:30", "07:00", True, "2026-12-04", at(6)))   # last night skipped
        self.assertFalse(server.in_window("20:30", "07:00", False, None, at(23)))
        self.assertFalse(server.in_window("00:00", "00:00", True, None, at(12)))
        self.assertTrue(server.in_window("16:00", "18:00", True, None, at(16)))
        self.assertFalse(server.in_window("16:00", "18:00", True, None, at(18)))


class TrustProxy(Base):
    trust = True

    def test_page_open_without_login(self):
        self.assertEqual(self.req("GET", "/api/state").status, 200)
        self.assertEqual(self.req("GET", "/login").status, 303)


class TvToken(Base):
    def test_tv_paths_use_the_token_not_the_login(self):
        self.assertEqual(self.req("GET", "/tv/settings").status, 401)
        self.assertIn(self.req("GET", "/tv/settings", headers={"Authorization": "Bearer tv-secret"}).status,
                      (200, 204))
        self.assertEqual(self.req("GET", "/tv/healthz").status, 200)
        self.assertEqual(self.req("GET", "/tv/icons/icon.svg").status, 200)


class SetPin(Base):
    trust = True
    js = {"Content-Type": "application/json", "Remote-User": "parent"}
    tv = {"Authorization": "Bearer tv-secret"}

    def setUp(self):
        super().setUp()
        server.Handler.pin_set = 0.0

    def test_hash_matches_the_launcher(self):
        # The same vector is in the launcher's FamilyPolicyTest, so the two can't drift apart.
        self.assertEqual(server.pin_hash("2468", bytes(range(16))), PIN_2468)

    def test_page_sends_only_the_hash(self):
        for bad in ('{"pin":"123"}', '{"pin":"123456789"}', '{"pin":"12a4"}', '{"pin":1234}', "{}"):
            self.assertEqual(self.req("PUT", "/api/pin", bad, self.js).status, 400, bad)
        r = self.req("PUT", "/api/pin", '{"pin":"2468"}', self.js)
        self.assertEqual(r.status, 200)
        self.assertEqual(self.req("PUT", "/api/pin", '{"pin":"1357"}', self.js).status, 400)   # 10 s apart
        cmd = json.loads(self.req("GET", "/tv/wait?v=-5", headers=self.tv).data)["cmd"]
        self.assertEqual(cmd["action"], "pin")
        length, stored = cmd["value"].split(":", 1)
        self.assertEqual(length, "4")
        it, salt, key = stored.split(":")
        import base64, hashlib
        self.assertEqual(hashlib.pbkdf2_hmac("sha256", b"2468", base64.b64decode(salt), int(it), 32),
                         base64.b64decode(key))
        state = json.loads(self.req("GET", "/api/state", headers=self.js).data)
        self.assertEqual((state["command"]["action"], state["command"]["value"]), ("pin", None))
        log = (self.dir / "activity.json").read_text()
        self.assertNotIn("2468", log)
        self.assertNotIn(salt, log)
        self.assertEqual([e for e in json.loads(log) if e["k"] in ("pin", "cmd")],
                         [{"by": "parent", "t": json.loads(log)[-1]["t"], "k": "pin"}])


class SetPasswordCli(unittest.TestCase):
    def test_from_stdin(self):
        d = tempfile.mkdtemp()
        with mock.patch("sys.stdin") as stdin:
            stdin.isatty.return_value = False
            stdin.readline.return_value = "correct horse\n"
            server.main(["--data", d, "--set-password"])
        self.assertTrue(server.Auth(Path(d)).login("correct horse"))
        self.assertEqual(oct(os.stat(Path(d) / "parent_password").st_mode & 0o777), "0o600")

class SilentLauncher(unittest.TestCase):
    def test_alerts_only_when_the_screen_is_on_and_reports_stopped(self):
        on = {"connected": True, "on": True}
        now = 10_000
        self.assertTrue(server.silent_due(on, now - server.SILENT_S - 1, now, False))
        self.assertTrue(server.silent_due(on, None, now, False))
        self.assertFalse(server.silent_due(on, now - 60, now, False))                    # reporting
        self.assertFalse(server.silent_due(on, now - server.SILENT_S - 1, now, True))    # already said
        self.assertFalse(server.silent_due({"connected": True, "on": False}, None, now, False))   # standby
        self.assertFalse(server.silent_due({"connected": True, "on": None}, None, now, False))    # not known
        self.assertFalse(server.silent_due({"connected": False, "on": True}, None, now, False))
        self.assertFalse(server.silent_due(None, None, now, False))                       # no remote



class WeekendHours(unittest.TestCase):
    def at(self, iso):
        return server.dt.datetime.fromisoformat(iso)

    def test_weekend_bedtime_follows_the_night_it_starts(self):
        we = {"start": "22:00", "end": "08:00"}
        bed = lambda iso: server.in_window("20:30", "07:00", True, None, self.at(iso), we, server.WEEKEND_NIGHTS)
        self.assertFalse(bed("2026-12-04T21:00"))   # Friday, later bedtime
        self.assertTrue(bed("2026-12-04T22:30"))
        self.assertTrue(bed("2026-12-05T07:30"))    # Saturday morning
        self.assertTrue(bed("2026-12-06T21:00"))    # Sunday is a school night
        self.assertFalse(bed("2026-12-07T07:30"))   # Monday morning

    def test_weekend_free_time_and_none(self):
        free = lambda iso, we: server.in_window("06:00", "08:00", True, None, self.at(iso), we, server.WEEKEND_DAYS)
        self.assertTrue(free("2026-12-05T09:00", {"start": "08:00", "end": "11:00"}))
        self.assertFalse(free("2026-12-05T07:00", {"start": "08:00", "end": "11:00"}))
        self.assertFalse(free("2026-12-05T07:00", {"start": "00:00", "end": "00:00"}))
        self.assertTrue(free("2026-12-07T07:00", {"start": "00:00", "end": "00:00"}))
        self.assertTrue(free("2026-12-05T07:00", None))

    def test_validate(self):
        ok = server.validate({"window_weekend": {"start": "08:00", "end": "11:00"}, "bed_weekend": None})
        self.assertEqual(ok["window_weekend"], {"start": "08:00", "end": "11:00"})
        self.assertIsNone(ok["bed_weekend"])
        with self.assertRaises(ValueError):
            server.validate({"bed_weekend": {"start": "8pm", "end": "07:00"}})

    def test_extra_minutes(self):
        x = {"day": "2026-12-05", "minutes": {"com.example.video": 15}}
        self.assertEqual(server.validate({"limit_extra": x})["limit_extra"], x)
        for bad in ({"day": "today", "minutes": {}}, {"day": "2026-12-05", "minutes": {"com.example.video": 0}},
                    {"day": "2026-12-05"}):
            with self.assertRaises(ValueError):
                server.validate({"limit_extra": bad})



class AskReason(unittest.TestCase):
    def test_reason_kept_with_the_ask(self):
        a = server.Asks()
        self.assertFalse(a.register("abcdefgh-1", "com.example.video", "Video", False, 1000))
        self.assertTrue(a.register("abcdefgh-1", "com.example.video", "Video", True, 1001, "My homework is done"))
        self.assertEqual(a.public(1002)["reason"], "My homework is done")

    def test_allow_for_a_while_hands_over_its_minutes_once(self):
        a = server.Asks()
        a.register("abcdefgh-1", "com.example.video", "Video", True, 1000)
        self.assertEqual(a.poll("abcdefgh-1", 1001), ("pending", None))
        self.assertTrue(a.answer("abcdefgh-1", True, 1002, 30))
        self.assertEqual(a.poll("abcdefgh-1", 1003), ("allowed", 30))
        self.assertEqual(a.poll("abcdefgh-1", 1004), ("used", None))
        a.register("abcdefgh-2", "com.example.video", "Video", True, 1005)
        self.assertTrue(a.answer("abcdefgh-2", True, 1006))
        self.assertEqual(a.poll("abcdefgh-2", 1007), ("allowed", None))


class AskMinutesRoute(Base):
    trust = True

    def test_page_allows_for_a_while(self):
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json"}
        js = {"Content-Type": "application/json", "Remote-User": "parent"}
        body = {"id": "abcdefgh-9", "pkg": "org.example.video", "label": "Video", "asked": True}
        self.assertEqual(self.req("PUT", "/tv/ask", json.dumps(body), tv).status, 200)
        for bad in ('{"id":"abcdefgh-9","answer":"allow","minutes":20}',
                    '{"id":"abcdefgh-9","answer":"deny","minutes":30}',
                    '{"id":"abcdefgh-9","answer":"allow","minutes":true}'):
            self.assertEqual(self.req("PUT", "/api/ask", bad, js).status, 400, bad)
        self.assertEqual(self.req("PUT", "/api/ask", '{"id":"abcdefgh-9","answer":"allow","minutes":30}', js).status, 200)
        got = json.loads(self.req("GET", "/tv/ask?id=abcdefgh-9", headers=tv).data)
        self.assertEqual(got, {"state": "allowed", "minutes": 30})
        log = json.loads((self.dir / "activity.json").read_text())
        self.assertEqual([(e["k"], e.get("minutes")) for e in log if e["k"] == "allow"], [("allow", 30)])


KID = {"id": "a1", "name": "Sam", "access": {"org.example.video": "open"}, "limits": {"org.example.video": 30},
       "bed_start": "19:30", "bed_end": "07:00", "bed_weekend": None, "limit_extra": None, "pins": {"xbox": True}}


class Profiles(unittest.TestCase):
    def test_avatar_is_one_of_the_pictures_or_null(self):
        ok = server.validate({"profiles": [KID | {"avatar": "🦊"}, KID | {"id": "b2", "name": "Ana"}]})
        self.assertEqual([p["avatar"] for p in ok["profiles"]], ["🦊", None])
        with self.assertRaises(ValueError):
            server.validate({"profiles": [KID | {"avatar": "<b>"}]})

    def test_profiles_are_checked(self):
        v = server.validate({"profiles": [KID]})
        self.assertEqual(v["profiles"], [KID | {"avatar": None}])
        self.assertEqual(server.validate({})["profiles"], [])
        two = dict(KID, id="b2")
        for bad in ([dict(KID, id="A 1")], [dict(KID, name="  ")], [KID, dict(two, name="sam")], [KID, dict(KID, name="Alex")],
                    [dict(KID, limits={"org.example.video": 0})], [dict(KID, bed_start="7pm")], [dict(KID, pins={"tv": True})],
                    [dict(KID, id=f"k{i}", name=f"K{i}") for i in range(7)], {"a1": KID}):
            with self.assertRaises(ValueError, msg=bad):
                server.validate({"profiles": bad})

    def test_screen_time_by_child(self):
        ts = lambda h, m=0: dt.datetime(2026, 12, 5, h, m).timestamp()
        ev = [{"t": ts(10), "k": "app", "label": "Video", "who": "Sam"},
              {"t": ts(10, 40), "k": "app", "label": "Video"},
              {"t": ts(11), "k": "app", "label": "Games", "who": "Alex"},
              {"t": ts(12), "k": "off"}]
        self.assertAlmostEqual(server.screen_minutes(ev, ts(13), who="Sam")[dt.date(2026, 12, 5)]["Video"], 40)
        self.assertAlmostEqual(server.screen_minutes(ev, ts(13), who=None)[dt.date(2026, 12, 5)]["Video"], 20)
        self.assertAlmostEqual(server.screen_minutes(ev, ts(13))[dt.date(2026, 12, 5)]["Video"], 60)
        _, text = server.weekly_summary(ev, ts(19))
        self.assertIn("By child: Alex 1 h 00 min, Sam 40 min, Everyone 20 min.", text)
        _, text = server.weekly_summary([e for e in ev if "who" not in e], ts(19))
        self.assertNotIn("By child", text)


class ProfilesLive(Base):
    trust = True

    def setUp(self):
        super().setUp()
        self.tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json"}
        r = self.req("PUT", "/tv/settings", json.dumps({"settings": {"profiles": [KID]}}), self.tv)
        self.assertEqual(r.status, 200)

    def status(self, **kw):
        body = {"screen": True, "pkg": "org.example.video", "label": "Video"} | kw
        self.assertEqual(self.req("PUT", "/tv/status", json.dumps(body), self.tv).status, 200)

    def test_who_is_watching_marks_the_screen_time(self):
        self.status()
        self.status(profile="a1", used={"org.example.video": 12},
                    used_by={"_": {}, "a1": {"org.example.video": 12}, "../x": {"org.example.video": 1}})
        state = json.loads(self.req("GET", "/api/state").data)
        self.assertEqual((state["status"]["profile"], state["status"]["who"]), ("a1", "Sam"))
        self.assertEqual(state["status"]["used_by"], {"_": {}, "a1": {"org.example.video": 12}})
        apps = [e for e in json.loads((self.dir / "activity.json").read_text()) if e["k"] == "app"]
        self.assertEqual([e.get("who") for e in apps], [None, "Sam"])   # same app, new watcher: a new line

    def test_set_who_from_the_page(self):
        js = {"Content-Type": "application/json", "Remote-User": "parent"}
        self.assertEqual(self.req("PUT", "/api/command", '{"action":"profile","value":"a1"}', js).status, 200)
        self.assertEqual(self.req("PUT", "/api/command", '{"action":"profile","value":""}', js).status, 200)
        self.assertEqual(self.req("PUT", "/api/command", '{"action":"profile","value":"A 1"}', js).status, 400)

    def test_ask_names_the_child(self):
        body = {"id": "abcdefgh-2", "pkg": "org.example.video", "label": "Video", "asked": True, "who": "Sam"}
        self.assertEqual(self.req("PUT", "/tv/ask", json.dumps(body), self.tv).status, 200)
        state = json.loads(self.req("GET", "/api/state").data)
        self.assertEqual(state["ask"]["who"], "Sam")

    def test_home_assistant_bedtime_follows_the_child(self):
        old = server.Handler.ha_sha
        server.Handler.ha_sha = hashlib.sha256(b"ha-secret").hexdigest()
        self.addCleanup(setattr, server.Handler, "ha_sha", old)
        self.status(profile="a1")
        st = json.loads(self.req("GET", "/ha/state", headers={"Authorization": "Bearer ha-secret"}).data)
        self.assertEqual(st["watching"], "Sam")
        want = server.in_window("19:30", "07:00", True, None, dt.datetime.now())
        self.assertEqual(st["bedtime"], want)


if __name__ == "__main__":
    unittest.main()


class Updates(Base):
    """The page offers a launcher build to the TV: metadata and the file, both behind the TV's token."""

    def test_offer_and_download(self):
        tv = {"Authorization": "Bearer tv-secret"}
        server.Handler.update_dir = Path(self.dir) / "update"
        self.addCleanup(setattr, server.Handler, "update_dir", None)
        self.assertEqual(self.req("GET", "/tv/update", headers=tv).status, 204)   # nothing offered
        server.Handler.update_dir.mkdir()
        apk = b"PK\x03\x04 not really an apk" * 100
        sha = hashlib.sha256(apk).hexdigest()
        (server.Handler.update_dir / "update.apk").write_bytes(apk)
        (server.Handler.update_dir / "update.json").write_text(json.dumps({"name": "1.3.0", "code": 110300, "sha256": sha}))
        self.assertEqual(self.req("GET", "/tv/update").status, 401)
        self.assertEqual(self.req("GET", "/tv/update.apk").status, 401)
        r = self.req("GET", "/tv/update", headers=tv)
        self.assertEqual(json.loads(r.data), {"name": "1.3.0", "code": 110300, "sha256": sha, "size": len(apk)})
        r = self.req("GET", "/tv/update.apk", headers=tv)
        self.assertEqual((r.status, r.data, r.getheader("Content-Type")), (200, apk, "application/vnd.android.package-archive"))
        for bad in ({"name": "1.3.0", "code": "110300", "sha256": sha}, {"name": "../x", "code": 1, "sha256": sha},
                    {"name": "1.3.0", "code": 1, "sha256": "zz"}, {"name": "1.3.0", "code": True, "sha256": sha}):
            (server.Handler.update_dir / "update.json").write_text(json.dumps(bad))
            self.assertEqual(self.req("GET", "/tv/update", headers=tv).status, 204, bad)
            self.assertEqual(self.req("GET", "/tv/update.apk", headers=tv).status, 404)



class Restart(Base):
    trust = True

    def test_restart_command_weekly_switch_and_events(self):
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json"}
        js = {"Content-Type": "application/json", "Remote-User": "parent"}
        self.assertEqual(self.req("PUT", "/api/command", '{"action":"restart"}', js).status, 200)
        doc = json.loads(self.req("GET", "/api/state").data)
        self.assertIs(doc["settings"]["restart_weekly"], False)
        st = dict(doc["settings"], restart_weekly=True)
        self.assertEqual(self.req("PUT", "/api/settings", json.dumps({"rev": doc["rev"], "settings": st}), js).status, 200)
        doc = json.loads(self.req("GET", "/api/state").data)
        self.assertIs(doc["settings"]["restart_weekly"], True)
        # A launcher before 1.4.0 pushes its settings without the switch: it stays on.
        old = {k: v for k, v in doc["settings"].items() if k != "restart_weekly"}
        self.assertEqual(self.req("PUT", "/tv/settings", json.dumps({"settings": old}), tv).status, 200)
        self.assertIs(json.loads(self.req("GET", "/api/state").data)["settings"]["restart_weekly"], True)
        self.assertEqual(self.req("PUT", "/tv/event", '{"kind":"restart","label":"weekly"}', tv).status, 200)
        log = json.loads(self.req("GET", "/api/activity").data)["events"]
        self.assertEqual([e.get("on") for e in log if e["k"] == "restartweekly"], [True])
        self.assertEqual([e.get("label") for e in log if e["k"] == "restart"], ["weekly"])
        # Nightly: a separate flag; a launcher before 1.5.0 pushes without it and it stays on.
        doc = json.loads(self.req("GET", "/api/state").data)
        self.assertIs(doc["settings"]["restart_nightly"], False)
        st = dict(doc["settings"], restart_nightly=True)
        self.assertEqual(self.req("PUT", "/api/settings", json.dumps({"rev": doc["rev"], "settings": st}), js).status, 200)
        old = {k: v for k, v in st.items() if k != "restart_nightly"}
        self.assertEqual(self.req("PUT", "/tv/settings", json.dumps({"settings": old}), tv).status, 200)
        self.assertIs(json.loads(self.req("GET", "/api/state").data)["settings"]["restart_nightly"], True)
        log = json.loads(self.req("GET", "/api/activity").data)["events"]
        self.assertEqual([e.get("on") for e in log if e["k"] == "restartnightly"], [True])


class Backgrounds(Base):
    trust = True

    def test_add_fetch_switch_delete_and_old_launcher(self):
        tv = {"Authorization": "Bearer tv-secret", "Content-Type": "application/json"}
        js = {"Content-Type": "application/json", "Remote-User": "parent"}
        jpeg = b"\xff\xd8\xff\xe0" + b"x" * 1000
        self.assertEqual(self.req("PUT", "/api/backgrounds", b"not a jpeg", {"Remote-User": "parent"}).status, 400)
        r = self.req("PUT", "/api/backgrounds", jpeg, {"Remote-User": "parent", "Content-Type": "image/jpeg"})
        self.assertEqual(r.status, 200)
        bid = json.loads(r.data)["id"]
        doc = json.loads(self.req("GET", "/api/state").data)
        self.assertEqual(doc["settings"]["backgrounds"], [bid])
        self.assertEqual(doc["settings"]["background_source"], "look")
        self.assertEqual(self.req("GET", f"/api/backgrounds/{bid}.jpg").data, jpeg)
        self.assertEqual(self.req("GET", f"/tv/backgrounds/{bid}.jpg").status, 401)
        self.assertEqual(self.req("GET", f"/tv/backgrounds/{bid}.jpg", None, tv).data, jpeg)
        st = dict(doc["settings"], background_source="mine", background_minutes=60)
        self.assertEqual(self.req("PUT", "/api/settings", json.dumps({"rev": doc["rev"], "settings": st}), js).status, 200)
        bad = dict(st, background_minutes=7)
        doc = json.loads(self.req("GET", "/api/state").data)
        self.assertEqual(self.req("PUT", "/api/settings", json.dumps({"rev": doc["rev"], "settings": bad}), js).status, 400)
        # A launcher before 1.5.0 pushes without the keys: the pictures and the choice stay.
        old = {k: v for k, v in doc["settings"].items() if not k.startswith("background")}
        self.assertEqual(self.req("PUT", "/tv/settings", json.dumps({"settings": old}), tv).status, 200)
        s = json.loads(self.req("GET", "/api/state").data)["settings"]
        self.assertEqual((s["backgrounds"], s["background_source"], s["background_minutes"]), ([bid], "mine", 60))
        self.assertEqual(self.req("DELETE", f"/api/backgrounds?id={bid}", None, {"Remote-User": "parent"}).status, 200)
        self.assertEqual(json.loads(self.req("GET", "/api/state").data)["settings"]["backgrounds"], [])
        self.assertEqual(self.req("GET", f"/api/backgrounds/{bid}.jpg").status, 404)
        log = json.loads(self.req("GET", "/api/activity").data)["events"]
        self.assertEqual([e.get("added") for e in log if e["k"] == "bg"], [1, -1])
        self.assertEqual([e.get("mine") for e in log if e["k"] == "bgsource"], [True])
