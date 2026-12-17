"""ASSAGA HUB server - the meeting point between the home-server apps and the phones.

Python stdlib only. See ../HUB-API.md for the protocol.
  apps   --publish-->  hub  --SSE-->  ASSAGA HUB on the phone
  hub    --manifest/status/action-->  apps
  phones --report-->   hub  --devices-->  apps
"""
import json
import os
import queue
import secrets
import sqlite3
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BIND = os.environ.get("BIND", "127.0.0.1")
PORT = int(os.environ.get("PORT", "8820"))
DATA = os.environ.get("DATA", "/data")
POLL = int(os.environ.get("POLL", "60"))
KEEP_EVENTS = 3000

DEFAULT_APPS = [
    {"id": "guard", "name": "HOME GUARD", "base_url": "http://127.0.0.1:8816"},
    {"id": "noc", "name": "NOC", "base_url": "http://127.0.0.1:8810"},
    {"id": "tv", "name": "ASSAGA TV", "base_url": "http://127.0.0.1:8811"},
    {"id": "control", "name": "KASPER CONTROL", "base_url": "http://127.0.0.1:8812"},
    {"id": "music", "name": "ASSAGA MUSIC", "base_url": "http://127.0.0.1:8096"},
    {"id": "tracks", "name": "KASPER TRACKS", "base_url": "http://127.0.0.1:4319"},
    {"id": "forwarder", "name": "FORWARDER", "base_url": "http://127.0.0.1:8790"},
    {"id": "i8", "name": "I8 NEWS", "base_url": "http://127.0.0.1:8788"},
    {"id": "drive", "name": "ASSAGA DRIVE", "base_url": "http://127.0.0.1:8813"},
    {"id": "hub", "name": "ASSAGA HUB", "base_url": ""},
]

lock = threading.RLock()
db = None
apps = {}            # id -> {id, name, base_url, token}
app_state = {}       # id -> {reachable, manifest, status, status_ts}
subscribers = set()  # queue.Queue per open SSE stream
sub_lock = threading.Lock()


def log(*a):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), *a, flush=True)


# ---------------------------------------------------------------- storage
def init():
    global db
    os.makedirs(DATA, exist_ok=True)
    db = sqlite3.connect(os.path.join(DATA, "hub.db"), check_same_thread=False)
    db.row_factory = sqlite3.Row
    db.executescript("""
        CREATE TABLE IF NOT EXISTS events(
          id INTEGER PRIMARY KEY AUTOINCREMENT, ts REAL, app TEXT, kind TEXT, level TEXT,
          title TEXT, body TEXT, url TEXT, tag TEXT, silent INTEGER DEFAULT 0, data TEXT);
        CREATE TABLE IF NOT EXISTS devices(
          id TEXT PRIMARY KEY, name TEXT, last_seen REAL, report TEXT);
    """)
    db.commit()
    load_apps()


def load_apps():
    path = os.path.join(DATA, "apps.json")
    try:
        with open(path, encoding="utf-8") as f:
            lst = json.load(f)
    except (OSError, ValueError):
        lst = DEFAULT_APPS
    changed = False
    for a in lst:
        if not a.get("token"):
            a["token"] = secrets.token_hex(16)
            changed = True
    if changed or not os.path.exists(path):
        with open(path + ".tmp", "w", encoding="utf-8") as f:
            json.dump(lst, f, ensure_ascii=False, indent=2)
        os.replace(path + ".tmp", path)
        os.chmod(path, 0o600)
    with lock:
        apps.clear()
        apps.update({a["id"]: a for a in lst})


def app_by_token(token):
    for a in apps.values():
        if token and secrets.compare_digest(a["token"], token):
            return a
    return None


def event_json(r):
    d = dict(r)
    d["silent"] = bool(d["silent"])
    d["data"] = json.loads(d["data"]) if d["data"] else None
    d["app_name"] = apps.get(d["app"], {}).get("name", d["app"])
    return d


def publish(app, body):
    level = body.get("level") if body.get("level") in ("info", "warn", "alert") else "info"
    row = (time.time(), app["id"], str(body.get("kind", "event"))[:40], level,
           str(body.get("title", ""))[:200], str(body.get("body", ""))[:2000],
           str(body.get("url", "") or "")[:500] or None, str(body.get("tag", "") or "")[:120] or None,
           1 if body.get("silent") else 0, json.dumps(body["data"], ensure_ascii=False) if body.get("data") else None)
    with lock:
        cur = db.execute("INSERT INTO events(ts,app,kind,level,title,body,url,tag,silent,data) "
                         "VALUES(?,?,?,?,?,?,?,?,?,?)", row)
        eid = cur.lastrowid
        db.execute("DELETE FROM events WHERE id <= ?", (eid - KEEP_EVENTS,))
        db.commit()
        ev = event_json(db.execute("SELECT * FROM events WHERE id=?", (eid,)).fetchone())
    with sub_lock:
        for q in list(subscribers):
            try:
                q.put_nowait(ev)
            except queue.Full:
                pass
    log(f"publish {app['id']}/{ev['kind']} [{level}] {ev['title']}")
    return eid


def touch_device(dev_id, name=None, report=None):
    if not dev_id:
        return
    dev_id = str(dev_id)[:64]
    with lock:
        db.execute("INSERT INTO devices(id,name,last_seen,report) VALUES(?,?,?,?) "
                   "ON CONFLICT(id) DO UPDATE SET last_seen=excluded.last_seen, "
                   "name=COALESCE(excluded.name, devices.name), report=COALESCE(excluded.report, devices.report)",
                   (dev_id, name, time.time(), json.dumps(report, ensure_ascii=False) if report else None))
        db.commit()


def devices():
    with lock:
        rows = [dict(r) for r in db.execute("SELECT * FROM devices ORDER BY last_seen DESC")]
    for r in rows:
        r["report"] = json.loads(r["report"]) if r["report"] else None
    return rows


# ---------------------------------------------------------------- app polling
def http_json(url, body=None, timeout=5):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data else "GET",
                                 headers={"Content-Type": "application/json", "User-Agent": "assaga-hub"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read() or b"{}")


def poll_apps():
    while True:
        for a in list(apps.values()):
            if not a.get("base_url"):
                continue
            st = app_state.setdefault(a["id"], {"reachable": False, "manifest": None, "status": None, "status_ts": 0})
            try:
                if st["manifest"] is None or time.time() - st.get("manifest_ts", 0) > 600:
                    st["manifest"] = http_json(a["base_url"] + "/hub/v1/manifest")
                    st["manifest_ts"] = time.time()
                st["status"] = http_json(a["base_url"] + "/hub/v1/status")
                st["status_ts"] = time.time()
                st["reachable"] = True
            except Exception:
                st["reachable"] = st["manifest"] is not None and time.time() - st.get("status_ts", 0) < 3 * POLL
                if time.time() - st.get("status_ts", 0) > 3 * POLL:
                    st["manifest"], st["status"] = None, None
        time.sleep(POLL)


# ---------------------------------------------------------------- location watchdog
# The hub app sends location to KASPER TRACKS and adds a "tracking" block to its report every
# 10 minutes. The phone being alive while no fix comes, or points piling up unsent, means
# something on the phone is broken: tell the user right away instead of finding a hole later.
TRACK_NO_FIX = 25 * 60
TRACK_STUCK = 40 * 60
TRACK_SILENT = 45 * 60
track_alerts = {}


def tracking_problem(dev, now):
    rep = dev.get("report") or {}
    t = rep.get("tracking")
    if not isinstance(t, dict) or not t.get("enabled"):
        return None
    if now - (dev.get("last_seen") or 0) > TRACK_SILENT:
        return "silent", "הטלפון לא דיווח לשרת כבר %d דקות (כבוי, בלי רשת, או שה-HUB נעצר)" % ((now - dev["last_seen"]) // 60)
    if not t.get("permission"):
        return "permission", "ל-HUB אין הרשאת מיקום"
    seen = rep.get("ts") or dev.get("last_seen") or now
    if t.get("last_fix") and seen - t["last_fix"] > TRACK_NO_FIX:
        return "no_fix", "הטלפון מחובר, אבל לא התקבל מיקום כבר %d דקות" % ((seen - t["last_fix"]) // 60)
    if t.get("queued", 0) > 0 and t.get("last_sent") and seen - t["last_sent"] > TRACK_STUCK:
        return "stuck", "%d נקודות מיקום תקועות בטלפון (%s)" % (t["queued"], t.get("error") or "לא נשלחות")
    return None


def watch_tracking():
    app = apps.get("tracks") or {"id": "tracks"}
    while True:
        time.sleep(120)
        try:
            now = time.time()
            for dev in devices():
                code, problem = tracking_problem(dev, now) or (None, None)
                key = dev["id"]
                tag = "tracking-" + key[:40]
                name = dev.get("name") or "הטלפון"
                if problem and track_alerts.get(key) != code:
                    track_alerts[key] = code
                    publish(app, {"kind": "tracking", "level": "warn", "tag": tag,
                                  "title": "המיקום לא מגיע מ-" + name, "body": problem})
                elif not problem and key in track_alerts:
                    del track_alerts[key]
                    publish(app, {"kind": "tracking", "level": "info", "tag": tag,
                                  "title": "המיקום חזר להגיע מ-" + name, "body": "הכל תקין"})
        except Exception as e:
            log("watch_tracking:", e)


def refresh_app(app_id):
    a = apps.get(app_id)
    if not a or not a.get("base_url"):
        return
    try:
        app_state.setdefault(app_id, {})["status"] = http_json(a["base_url"] + "/hub/v1/status")
        app_state[app_id]["status_ts"] = time.time()
    except Exception:
        pass


# ---------------------------------------------------------------- APK updates
# DATA/apks/<package>.apk + <package>.json, written by ../publish-apk.sh. The phone
# compares versionCode with what is installed and installs newer ones itself.
APK_DIR = os.path.join(DATA, "apks")
APK_NAME = __import__("re").compile(r"^[A-Za-z0-9._-]+\.apk$")


def apk_list():
    out = []
    if not os.path.isdir(APK_DIR):
        return out
    for f in sorted(os.listdir(APK_DIR)):
        if not f.endswith(".json"):
            continue
        try:
            with open(os.path.join(APK_DIR, f), encoding="utf-8") as fh:
                m = json.load(fh)
            apk = m.get("file", "")
            if not APK_NAME.match(apk) or not os.path.isfile(os.path.join(APK_DIR, apk)):
                continue
            m["url"] = "/api/v1/updates/" + apk
            out.append(m)
        except (OSError, ValueError) as e:
            log("bad apk manifest", f, e)
    return out


# ---------------------------------------------------------------- HTTP
class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def send_apk(self, name):
        path = os.path.join(APK_DIR, name)
        if not APK_NAME.match(name) or not os.path.isfile(path):
            return self.send_json({"error": "not found"}, 404)
        size = os.path.getsize(path)
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Length", str(size))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        with open(path, "rb") as fh:
            while True:
                chunk = fh.read(256 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def log_message(self, *a):
        pass

    def send_json(self, obj, code=200):
        b = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(b)

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return json.loads(self.rfile.read(min(n, 200000)) or b"{}")

    def caller(self):
        auth = self.headers.get("Authorization", "")
        return app_by_token(auth[7:].strip() if auth.startswith("Bearer ") else self.headers.get("X-Hub-Token"))

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        one = lambda k, d=None: q.get(k, [d])[0]
        if u.path == "/api/v1/stream":
            return self.stream(one("since") or self.headers.get("Last-Event-ID"), one("device"))
        if u.path == "/api/v1/events":
            since = int(one("since", "0") or 0)
            limit = max(1, min(500, int(one("limit", "50"))))
            sql, args = "SELECT * FROM events WHERE id > ?", [since]
            if one("app"):
                sql += " AND app=?"
                args.append(one("app"))
            with lock:
                rows = [event_json(r) for r in db.execute(sql + " ORDER BY id DESC LIMIT ?", args + [limit])]
                last = db.execute("SELECT MAX(id) m FROM events").fetchone()["m"] or 0
            return self.send_json({"events": rows, "last_id": last})
        if u.path == "/api/v1/apps":
            out = []
            for a in apps.values():
                st = app_state.get(a["id"], {})
                out.append({"id": a["id"], "name": a["name"], "reachable": bool(st.get("reachable")),
                            "manifest": st.get("manifest"), "status": st.get("status"),
                            "status_ts": st.get("status_ts", 0)})
            return self.send_json({"apps": out, "now": time.time()})
        if u.path == "/api/v1/devices":
            if not self.caller():
                return self.send_json({"error": "token required"}, 401)
            return self.send_json({"devices": devices(), "now": time.time()})
        if u.path == "/api/v1/updates":
            return self.send_json({"apps": apk_list(), "now": time.time()})
        if u.path.startswith("/api/v1/updates/"):
            return self.send_apk(u.path[len("/api/v1/updates/"):])
        if u.path in ("/", "/health"):
            return self.send_json({"ok": True, "service": "assaga-hub", "apps": len(apps),
                                   "streams": len(subscribers), "api": "/api/v1"})
        self.send_json({"error": "not found"}, 404)

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        try:
            body = self.body()
        except ValueError:
            return self.send_json({"error": "bad json"}, 400)
        if u.path == "/api/v1/publish":
            a = self.caller()
            if not a:
                return self.send_json({"error": "bad token"}, 401)
            if not body.get("title"):
                return self.send_json({"error": "title required"}, 400)
            return self.send_json({"ok": True, "id": publish(a, body)})
        if u.path == "/api/v1/report":
            dev = body.get("device") or {}
            rep = dict(body.get("report") or {}, ts=time.time())
            touch_device(dev.get("id"), str(dev.get("name") or "")[:80] or None, rep)
            return self.send_json({"ok": True})
        if u.path.startswith("/api/v1/apps/") and u.path.endswith("/action"):
            app_id = u.path.split("/")[4]
            a = apps.get(app_id)
            if not a or not a.get("base_url"):
                return self.send_json({"ok": False, "message": "אפליקציה לא ידועה"}, 404)
            try:
                r = http_json(a["base_url"] + "/hub/v1/action",
                              {"action": body.get("action"), "params": body.get("params") or {}}, timeout=15)
            except Exception as e:
                return self.send_json({"ok": False, "message": f"האפליקציה לא ענתה ({e.__class__.__name__})"}, 502)
            threading.Thread(target=refresh_app, args=(app_id,), daemon=True).start()
            return self.send_json(r)
        self.send_json({"error": "not found"}, 404)

    def stream(self, since, device):
        q = queue.Queue(maxsize=500)
        with sub_lock:
            subscribers.add(q)
        touch_device(device)
        try:
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Accel-Buffering", "no")
            self.end_headers()
            self.close_connection = True
            # catch up on what the phone missed
            try:
                since = int(since or 0)
            except ValueError:
                since = 0
            if since:
                with lock:
                    missed = [event_json(r) for r in db.execute(
                        "SELECT * FROM events WHERE id > ? ORDER BY id LIMIT 200", (since,))]
                for ev in missed:
                    self.send_event(ev)
            self.wfile.write(b": connected\n\n")
            self.wfile.flush()
            last_touch = time.time()
            while True:
                try:
                    ev = q.get(timeout=20)
                    self.send_event(ev)
                except queue.Empty:
                    self.wfile.write(b": ping\n\n")
                    self.wfile.flush()
                if device and time.time() - last_touch > 120:
                    touch_device(device)
                    last_touch = time.time()
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            with sub_lock:
                subscribers.discard(q)

    def send_event(self, ev):
        data = json.dumps(ev, ensure_ascii=False)
        self.wfile.write(f"id: {ev['id']}\nevent: notify\ndata: {data}\n\n".encode())
        self.wfile.flush()


def main():
    init()
    threading.Thread(target=poll_apps, daemon=True).start()
    threading.Thread(target=watch_tracking, daemon=True).start()
    log(f"ASSAGA HUB server on {BIND}:{PORT}, {len(apps)} apps")
    srv = ThreadingHTTPServer((BIND, PORT), Handler)
    srv.daemon_threads = True
    srv.serve_forever()


if __name__ == "__main__":
    main()
