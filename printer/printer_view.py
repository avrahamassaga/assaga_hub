#!/usr/bin/env python3
"""PRINTER VIEW: a live dashboard for the Ender 3 V3 KE, served from HOME-BIG.

Camera: ONE upstream connection to the printer (raw 1280x720@30 MJPEG over tcp :8081, see
camera/supervise.sh; falls back to mjpg_streamer on :8080), fanned out untouched to every viewer.
?q=lite gets a 640 px / 12 fps transcode for mobile data. Warm while a print runs or someone
watches; reconnects by itself; follows the printer's IP from /etc/homebox/devices.json (DHCP).

Status: one long SSH session to the printer runs a tiny loop against Klipper's API socket
(/tmp/klippy_uds) and prints a JSON line every second. Slicer metadata (estimated time, layers,
weight, thumbnail) is read once per file from the G-code itself.

Python stdlib only. Endpoints: / · /stream · /snapshot.jpg · /api/status · /api/history · /api/thumb · /health
"""
import base64
import json
import math
import os
import re
import shlex
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BIND = os.environ.get("BIND", "127.0.0.1")
PORT = int(os.environ.get("PORT", "8821"))
DEVICES = os.environ.get("DEVICES", "/etc/homebox/devices.json")
KEY = os.path.expanduser(os.environ.get("KE_KEY", "~/.ssh/id_ecdsa_ke"))
CAM_IDLE = 20                                  # seconds the camera keeps running after the last viewer
HERE = os.path.dirname(os.path.abspath(__file__))
HUB_URL = os.environ.get("HUB_URL", "").rstrip("/")     # ASSAGA HUB server, e.g. http://127.0.0.1:8820
HUB_TOKEN = os.environ.get("HUB_TOKEN", "")              # from /etc/homebox/secrets/printer-view.env
GCODES = "/usr/data/printer_data/gcodes"


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


def printer_ip():
    try:
        with open(DEVICES) as f:
            return json.load(f)["devices"]["printer-ke"]["ip"]
    except Exception:
        return None


def ssh_cmd(ip, remote):
    return ["ssh", "-T", "-o", "BatchMode=yes", "-o", "LogLevel=ERROR", "-o", "ConnectTimeout=10",
            "-o", "ServerAliveInterval=5", "-o", "ServerAliveCountMax=4",
            # EF = the Wi-Fi "voice" queue: the tiny status packets go ahead of the camera's video.
            "-o", "IPQoS=ef",
            "-o", "HostKeyAlias=printer-ke", "-o", "StrictHostKeyChecking=yes",
            "-i", KEY, f"root@{ip}", remote]


# ============================================================================ camera

class FrameBus:
    """Latest JPEG plus a condition, so every viewer always gets the newest frame (never a queue)."""

    def __init__(self):
        self.cond = threading.Condition()
        self.frame = None
        self.seq = 0
        self.at = 0.0
        self.fps = 0.0
        self._times = []

    def put(self, frame):
        now = time.time()
        self._times = [t for t in self._times if now - t < 3] + [now]
        with self.cond:
            self.frame, self.at = frame, now
            self.seq += 1
            t = self._times
            self.fps = (len(t) - 1) / (t[-1] - t[0]) if len(t) > 1 and t[-1] > t[0] else 0.0
            self.cond.notify_all()


def jpeg_size(frame):
    """(width, height) from the SOF marker, or None."""
    i = 2
    try:
        while i < min(len(frame), 4096):
            if frame[i] != 0xFF:
                return None
            m = frame[i + 1]
            ln = int.from_bytes(frame[i + 2:i + 4], "big")
            if m in (0xC0, 0xC1, 0xC2):
                return int.from_bytes(frame[i + 7:i + 9], "big"), int.from_bytes(frame[i + 5:i + 7], "big")
            i += 2 + ln
    except IndexError:
        pass
    return None


class Camera:
    """HD: the camera's own JPEGs, untouched (best quality, no CPU).
    Source: tcp :8081 on the printer (raw MJPEG from v4l2-ctl, 1280x720@30), falling back to the
    old mjpg_streamer on :8080 if that is what runs there.
    Lite: an ffmpeg transcoder fed from HD frames, started only while someone watches in lite mode."""

    def __init__(self):
        self.hd = FrameBus()
        self.lite = FrameBus()
        self.cond = self.hd.cond          # kept for the snapshot / status code
        self.viewers = 0
        self.lite_viewers = 0
        self.wanted_until = 0.0
        self.error = "idle"
        self.source = None
        self.res = None
        self.kbps = 0.0
        self._bytes = []
        self.sock = None
        self.lite_proc = None
        self._lite_feed = threading.Event()
        threading.Thread(target=self._run, daemon=True, name="camera").start()
        threading.Thread(target=self._lite_run, daemon=True, name="camera-lite").start()

    # compatibility with the rest of the file
    @property
    def frame(self):
        return self.hd.frame

    @property
    def at(self):
        return self.hd.at

    def want(self, seconds=CAM_IDLE):
        with self.hd.cond:
            self.wanted_until = max(self.wanted_until, time.time() + seconds)
            self.hd.cond.notify_all()

    def _needed(self):
        # While a print runs the camera stays warm: opening the page is instant, and a drop is
        # repaired before anyone looks.
        printing = PRINTER_STATE.get("state") in ("printing", "paused")
        return self.viewers > 0 or self.lite_viewers > 0 or time.time() < self.wanted_until or printing

    def _publish(self, frame):
        if self.res is None or self.hd.seq % 150 == 0:
            self.res = jpeg_size(frame) or self.res
        self.hd.put(frame)
        if self.lite_viewers:
            self._lite_feed.set()
        self.error = ""

    def _count(self, n):
        now = time.time()
        self._bytes = [(t, b) for t, b in self._bytes if now - t < 3] + [(now, n)]
        span = now - self._bytes[0][0]
        self.kbps = sum(b for _, b in self._bytes) / 1024 / span if span > 0.5 else 0.0

    def _run(self):
        fails = 0
        while True:
            with self.hd.cond:
                while not self._needed():
                    self.error, self.source = "idle", None
                    self.hd.cond.wait(5)
            ip = printer_ip()
            if not ip:
                self.error = "no printer ip"
                time.sleep(3)
                continue
            started = time.time()
            try:
                self._tcp(ip)
                fails = 0
            except ConnectionRefusedError:
                # Nothing on :8081: the printer runs the old mjpg_streamer.
                try:
                    self._mjpg(ip)
                except Exception as e:
                    self.error = f"camera: {e}"
            except Exception as e:
                self.error = f"camera: {type(e).__name__}: {e}"
            finally:
                if self.sock:
                    try:
                        self.sock.close()
                    except OSError:
                        pass
                    self.sock = None
            if time.time() - started < 5:
                fails += 1
            # The printer's nc takes ~1 s to listen again after a disconnect.
            time.sleep(min(1 + fails, 5))

    def _tcp(self, ip):
        import socket
        self.sock = sock = socket.create_connection((ip, 8081), timeout=4)
        sock.settimeout(5)                    # no byte for 5 s = stalled: reconnect
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 << 20)
        self.source = f"tcp://{ip}:8081"
        self.error = "connecting"
        log("camera: connected", self.source)
        buf = bytearray()
        synced = False
        while self._needed():
            chunk = sock.recv(262144)
            if not chunk:
                raise ConnectionError("camera closed the stream")
            self._count(len(chunk))
            buf += chunk
            while True:
                s = buf.find(b"\xff\xd8\xff")
                if s < 0:
                    del buf[:max(0, len(buf) - 2)]
                    break
                e = buf.find(b"\xff\xd9", s + 4)
                if e < 0:
                    if s:
                        del buf[:s]
                    break
                frame = bytes(buf[s:e + 2])
                del buf[:e + 2]
                # The first frame after connecting may be cut (stale pipe data): skip it.
                if synced:
                    self._publish(frame)
                synced = True
            if len(buf) > 8 << 20:
                buf.clear()

    def _mjpg(self, ip):
        import http.client
        conn = http.client.HTTPConnection(ip, 8080, timeout=6)
        conn.request("GET", "/?action=stream")
        r = conn.getresponse()
        self.source = f"http://{ip}:8080 (mjpg_streamer)"
        log("camera: fallback", self.source)
        try:
            while self._needed():
                ln = None
                while True:
                    line = r.fp.readline(512)
                    if not line:
                        raise ConnectionError("stream ended")
                    if line.lower().startswith(b"content-length:"):
                        ln = int(line.split(b":")[1])
                    if line in (b"\r\n", b"\n") and ln:
                        break
                frame = r.fp.read(ln)
                self._count(len(frame))
                self._publish(frame)
        finally:
            conn.close()

    # ---------------------------------------------------------------- lite (for mobile data)
    def _lite_run(self):
        while True:
            self._lite_feed.wait(5)
            if not self.lite_viewers:
                if self.lite_proc:
                    self.lite_proc.kill()
                    self.lite_proc = None
                self._lite_feed.clear()
                continue
            if not self.lite_proc or self.lite_proc.poll() is not None:
                self._lite_start()
            self._lite_feed.clear()
            f = self.hd.frame
            # 12 fps is plenty on mobile; drop the rest here instead of in ffmpeg.
            if f and time.time() - getattr(self, "_lite_last", 0) >= 1 / 12:
                self._lite_last = time.time()
                try:
                    self.lite_proc.stdin.write(f)
                    self.lite_proc.stdin.flush()
                except (BrokenPipeError, OSError, AttributeError):
                    self.lite_proc = None

    def _lite_start(self):
        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "fatal", "-f", "mjpeg", "-i", "pipe:0", "-an", "-vf", "scale=640:-2", "-c:v", "mjpeg", "-q:v", "7",
               "-f", "image2pipe", "pipe:1"]
        p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
        self.lite_proc = p

        def reader():
            buf = b""
            while True:
                chunk = p.stdout.read(65536)
                if not chunk:
                    return
                buf += chunk
                while True:
                    s = buf.find(b"\xff\xd8")
                    e = buf.find(b"\xff\xd9", s + 2) if s >= 0 else -1
                    if s < 0 or e < 0:
                        break
                    self.lite.put(buf[s:e + 2])
                    buf = buf[e + 2:]
        threading.Thread(target=reader, daemon=True, name="lite-reader").start()

    def bus(self, lite):
        return self.lite if lite else self.hd

    def state(self):
        age = time.time() - self.hd.at if self.hd.at else None
        return {"fps": round(self.hd.fps, 1), "age": round(age, 1) if age is not None else None,
                "viewers": self.viewers, "lite_viewers": self.lite_viewers, "error": self.error,
                "size": len(self.hd.frame or b""), "res": "%dx%d" % self.res if self.res else None,
                "kbps": round(self.kbps), "source": self.source}


PRINTER_STATE = {}        # filled by Printer, read by Camera (keep warm while printing)
CAM = Camera()


# ============================================================================ printer status

# Runs on the printer (its own python3). One JSON line a second, until Klipper's socket closes.
REMOTE_LOOP = r'''
import json, socket, sys, time
s = socket.socket(socket.AF_UNIX); s.connect("/tmp/klippy_uds"); s.settimeout(15)
buf = b""; n = [0]
def call(m, p):
    global buf
    n[0] += 1
    s.sendall((json.dumps({"id": n[0], "method": m, "params": p}) + "\x03").encode())
    while True:
        while b"\x03" not in buf:
            d = s.recv(65536)
            if not d: sys.exit(3)
            buf += d
        msg, buf = buf.split(b"\x03", 1)
        r = json.loads(msg)
        if r.get("id") == n[0]: return r
info = call("info", {}).get("result", {})
objs = call("objects/list", {}).get("result", {}).get("objects", [])
want = {"print_stats": None, "virtual_sdcard": None, "extruder": None, "heater_bed": None,
        "toolhead": ["position", "homed_axes"], "gcode_move": ["speed_factor", "extrude_factor", "gcode_position"],
        "motion_report": ["live_velocity"], "display_status": None, "webhooks": None, "idle_timeout": ["state"]}
for o in objs:
    if o.split()[0] in ("fan", "heater_fan", "controller_fan", "temperature_sensor", "temperature_fan", "fan_generic", "output_pin"):
        want[o] = None
want = dict((k, v) for k, v in want.items() if k in objs or k == "webhooks")
while True:
    r = call("objects/query", {"objects": want})
    sys.stdout.write(json.dumps({"st": r.get("result", {}).get("status"), "err": r.get("error"), "info": info}) + "\n")
    sys.stdout.flush()
    time.sleep(1)
'''

# Reads slicer metadata and the biggest PNG/JPG thumbnail from a G-code file. argv[1] = file name.
REMOTE_META = r'''
import json, re, sys, os, base64
p = os.path.join("/usr/data/printer_data/gcodes", sys.argv[1])
out = {}
try:
    size = os.path.getsize(p)
    with open(p, "rb") as f:
        head = f.read(600000)
        f.seek(max(0, size - 80000)); tail = f.read()
except Exception as e:
    print(json.dumps({"error": str(e)})); sys.exit()
text = (head + b"\n" + tail).decode("utf-8", "replace")
pats = {"estimate": r"^; estimated printing time(?: \(normal mode\))?\s*=\s*(.+)$", "layers": r"^; total layer(?:s count| number)\s*[:=]\s*(\d+)",
        "grams": r"^; (?:total )?filament used \[g\]\s*=\s*([\d.]+)", "meters": r"^; filament used \[mm\]\s*=\s*([\d.]+)",
        "material": r"^; filament_type\s*=\s*(\S+)", "layer_height": r"^; layer_height\s*=\s*([\d.]+)",
        "first_layer": r"^; (?:initial_layer_print_height|first_layer_height)\s*=\s*([\d.]+)", "max_z": r"^; max_z_height\s*:\s*([\d.]+)",
        "density": r"^; filament_density\s*[:=]\s*([\d.]+)", "diameter": r"^; filament_diameter\s*[:=]\s*([\d.]+)",
        "nozzle": r"^; nozzle_diameter\s*=\s*([\d.]+)", "slicer": r"^; generated by (.+?)(?: on .*)?$"}
for k, rx in pats.items():
    m = re.search(rx, text, re.M | re.I)
    if m: out[k] = m.group(1).strip()
best = None
for m in re.finditer(r"^; thumbnail(?:_(\w+))? begin (\d+)[x ](\d+) \d+\s*$(.*?)^; thumbnail(?:_\w+)? end", head.decode("utf-8", "replace"), re.M | re.S):
    kind = (m.group(1) or "PNG").upper()
    if kind not in ("PNG", "JPG"): continue
    w = int(m.group(2))
    data = "".join(l[1:].strip() for l in m.group(4).splitlines() if l.startswith(";"))
    if not best or w > best[0]: best = (w, kind, data)
if best:
    out["thumb"] = best[2]; out["thumb_type"] = "image/png" if best[1] == "PNG" else "image/jpeg"
print(json.dumps(out))
'''


def parse_duration(s):
    """'3h 0m 27s' / '1d 2h' → seconds."""
    if not s:
        return None
    total = 0
    for n, u in re.findall(r"([\d.]+)\s*([dhms])", s):
        total += float(n) * {"d": 86400, "h": 3600, "m": 60, "s": 1}[u]
    return total or None


def pretty_name(fn):
    base = os.path.basename(fn or "")
    base = re.sub(r"\.gcode$", "", base, flags=re.I)
    base = re.sub(r"_(PLA|PETG|ABS|TPU|ASA)(_\d+[dhms][\dhms]*)?$", "", base, flags=re.I)
    base = re.sub(r"\.(stl|3mf|step|obj)$", "", base, flags=re.I)
    return base.replace("_", " ").strip() or fn


class Printer:
    HISTORY_EVERY = 2.0
    HISTORY_KEEP = 30 * 60

    def __init__(self):
        self.lock = threading.Lock()
        self.raw = None
        self.at = 0.0
        self.error = "connecting"
        self.meta = {}
        self.meta_for = None
        self.thumb = None
        self.history = []          # [t, nozzle, nozzle_target, bed, bed_target]
        self._last_hist = 0.0
        self.proc = None
        self.session_at = 0.0      # when the current SSH session started
        self.drops = 0
        threading.Thread(target=self._run, daemon=True, name="printer").start()
        threading.Thread(target=self._watchdog, daemon=True, name="printer-dog").start()

    def _run(self):
        while True:
            ip = printer_ip()
            if not ip:
                self.error = "no printer ip"
                time.sleep(5)
                continue
            started = self.session_at = time.time()
            try:
                self.proc = subprocess.Popen(ssh_cmd(ip, "python3 -u -c " + shlex.quote(REMOTE_LOOP)),
                                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1)
                for line in self.proc.stdout:
                    try:
                        msg = json.loads(line)
                    except ValueError:
                        continue
                    self._update(msg)
            except Exception as e:
                self.error = str(e)
            finally:
                p, self.proc = self.proc, None
                if p:
                    try:
                        p.kill()
                    except Exception:
                        pass
                    err = (p.stderr.read() or "").strip()[-300:]
                    p.wait()
                    self.error = err or "connection closed"
                    log("printer:", self.error)
            self.drops += 1
            time.sleep(1 if time.time() - started > 30 else 4)

    def _watchdog(self):
        while True:
            time.sleep(3)
            p = self.proc
            # Silence is counted from the later of: last data, start of THIS session. (Counting only
            # from the last data killed every new session before it could connect: an endless loop.)
            # 20 s: on the printer's busy Wi-Fi a healthy session can pause for several seconds.
            if p and p.poll() is None and time.time() - max(self.at, self.session_at) > 20:
                log("printer: no data for 20 s, reconnecting")
                p.kill()

    def _update(self, msg):
        st = msg.get("st")
        if not st:
            self.error = str(msg.get("err") or "klipper not ready")
            return
        now = time.time()
        with self.lock:
            self.raw, self.at, self.error = st, now, ""
            self.info = msg.get("info") or {}
            if now - self._last_hist >= self.HISTORY_EVERY:
                self._last_hist = now
                ex, bed = st.get("extruder", {}), st.get("heater_bed", {})
                self.history.append([round(now), round(ex.get("temperature", 0), 1), ex.get("target", 0),
                                     round(bed.get("temperature", 0), 1), bed.get("target", 0)])
                cut = now - self.HISTORY_KEEP
                while self.history and self.history[0][0] < cut:
                    self.history.pop(0)
        PRINTER_STATE["state"] = (st.get("print_stats") or {}).get("state")
        NOTIFY.wake()
        fn = (st.get("print_stats") or {}).get("filename") or ""
        if fn and fn != self.meta_for:
            self.meta_for = fn
            threading.Thread(target=self._load_meta, args=(fn,), daemon=True).start()

    def _load_meta(self, fn):
        ip = printer_ip()
        try:
            r = subprocess.run(ssh_cmd(ip, "python3 -c " + shlex.quote(REMOTE_META) + " " + shlex.quote(fn)),
                               capture_output=True, text=True, timeout=40)
            meta = json.loads(r.stdout or "{}")
        except Exception as e:
            log("meta:", e)
            self.meta_for = None
            return
        thumb = meta.pop("thumb", None)
        with self.lock:
            self.meta = meta
            self.meta["file"] = fn
            self.thumb = (base64.b64decode(thumb), meta.get("thumb_type", "image/png")) if thumb else None
        log("meta:", fn, {k: v for k, v in meta.items() if k != "thumb"})

    # ---------------------------------------------------------------- the view model
    def status(self):
        with self.lock:
            st, at, meta = self.raw, self.at, dict(self.meta)
            has_thumb = self.thumb is not None
        now = time.time()
        # online = data in the last 45 s (one reconnect fits inside it); age lets the page say
        # "update delayed" for short gaps instead of "no connection".
        out = {"now": now, "cam": CAM.state(), "online": bool(st) and now - at < 45, "error": self.error,
               "age": round(now - at, 1) if at else None}
        if not st:
            return out
        ps = st.get("print_stats", {})
        vs = st.get("virtual_sdcard", {})
        ex, bed = st.get("extruder", {}), st.get("heater_bed", {})
        gm = st.get("gcode_move", {})
        wh = st.get("webhooks", {})
        state = ps.get("state") or "standby"
        fn = ps.get("filename") or ""
        if meta.get("file") != fn:
            meta = {}
        progress = float(vs.get("progress") or 0)
        if state == "complete":
            progress = 1.0
        elapsed = float(ps.get("print_duration") or 0)     # time actually printing (no heating/pauses)
        total_elapsed = float(ps.get("total_duration") or 0)
        estimate = parse_duration(meta.get("estimate"))

        # Remaining time: the slicer's estimate early on, the real pace (by file position) as the
        # print goes on. Byte progress alone overshoots badly in the first layers.
        remaining = None
        if state in ("printing", "paused"):
            by_slicer = max(0.0, estimate - elapsed) if estimate else None
            by_file = (elapsed / progress - elapsed) if progress > 0.02 and elapsed > 60 else None
            if by_slicer is not None and by_file is not None:
                w = min(1.0, progress) ** 2
                remaining = (1 - w) * by_slicer + w * by_file
            else:
                remaining = by_slicer if by_slicer is not None else by_file

        # Layer: Klipper's own counter when the G-code sets it, otherwise from the nozzle height.
        info = ps.get("info") or {}
        layers = info.get("total_layer") or (int(meta["layers"]) if meta.get("layers") else None)
        layer = info.get("current_layer")
        z = (gm.get("gcode_position") or [0, 0, 0, 0])[2]
        lh = float(meta.get("layer_height") or 0) or None
        fl = float(meta.get("first_layer") or 0) or lh
        if layer is None and lh and state in ("printing", "paused") and z > 0:
            layer = max(1, int(round((z - fl) / lh)) + 1)
            if layers:
                layer = min(layer, layers)

        # Filament: mm used so far → grams with the file's density and diameter.
        used_mm = float(ps.get("filament_used") or 0)
        dens = float(meta.get("density") or 1.24)
        dia = float(meta.get("diameter") or 1.75)
        used_g = used_mm * math.pi * (dia / 2) ** 2 * dens / 1000

        fans = {}
        sensors = {}
        for k, v in st.items():
            kind = k.split()[0]
            nm = k.split(" ", 1)[1] if " " in k else k
            if kind in ("fan", "heater_fan", "controller_fan", "fan_generic") and isinstance(v, dict):
                fans[nm] = round((v.get("speed") or 0) * 100)
            elif kind == "output_pin" and "fan" in nm.lower() and isinstance(v, dict):
                fans[nm] = round((v.get("value") or 0) * 100)   # Creality wires its fans as PWM pins (fan0 = part fan)
            elif kind in ("temperature_sensor", "temperature_fan") and isinstance(v, dict) and v.get("temperature") is not None:
                sensors[nm] = round(v["temperature"], 1)

        out.update({
            "klipper": wh.get("state"), "klipper_msg": (wh.get("state_message") or "").strip(),
            "state": state, "message": ps.get("message") or (st.get("display_status") or {}).get("message") or "",
            "file": fn, "name": pretty_name(fn), "material": meta.get("material"),
            "progress": round(progress * 100, 1),
            "elapsed": round(elapsed), "total_elapsed": round(total_elapsed),
            "estimate": round(estimate) if estimate else None,
            "remaining": round(remaining) if remaining is not None else None,
            "eta": round(now + remaining) if remaining is not None else None,
            "layer": layer, "layers": layers, "z": round(z, 2),
            "max_z": float(meta["max_z"]) if meta.get("max_z") else None,
            "nozzle": {"t": round(ex.get("temperature", 0), 1), "target": ex.get("target", 0), "power": round((ex.get("power") or 0) * 100)},
            "bed": {"t": round(bed.get("temperature", 0), 1), "target": bed.get("target", 0), "power": round((bed.get("power") or 0) * 100)},
            "fans": fans, "sensors": sensors,
            "speed": round((st.get("motion_report") or {}).get("live_velocity") or 0),
            "speed_factor": round((gm.get("speed_factor") or 1) * 100),
            "flow_factor": round((gm.get("extrude_factor") or 1) * 100),
            "filament_g": round(used_g, 1), "filament_total_g": float(meta["grams"]) if meta.get("grams") else None,
            "homed": (st.get("toolhead") or {}).get("homed_axes"),
            "idle": (st.get("idle_timeout") or {}).get("state"),
            "thumb": has_thumb, "slicer": meta.get("slicer"),
        })
        return out


class _Lazy:
    def wake(self):
        pass


NOTIFY = _Lazy()          # replaced below, once the Notifier class exists
PRINTER = Printer()


# ============================================================================ ASSAGA HUB notifications

def hub_publish(kind, level, title, body, tag="print", silent=False, data=None):
    if not (HUB_URL and HUB_TOKEN):
        log("hub: not configured, skipped:", title)
        return False
    import urllib.request
    msg = {"kind": kind, "level": level, "title": title, "body": body, "url": "/", "tag": tag, "silent": silent}
    if data:
        msg["data"] = data
    req = urllib.request.Request(HUB_URL + "/api/v1/publish", data=json.dumps(msg, ensure_ascii=False).encode(),
                                 headers={"Content-Type": "application/json", "Authorization": "Bearer " + HUB_TOKEN})
    for attempt in range(3):
        try:
            with urllib.request.urlopen(req, timeout=8) as r:
                r.read()
            log("hub:", kind, title)
            return True
        except Exception as e:
            log("hub publish failed:", e)
            time.sleep(3 * (attempt + 1))
    return False


def hm(sec):
    if sec is None:
        return "?"
    sec = int(sec)
    h, m = sec // 3600, (sec % 3600) // 60
    return f"{h}:{m:02d} ש׳" if h else f"{m} דק׳"


class Notifier:
    """Watches the printer's state and tells the phone about what matters: started (quietly),
    10 minutes left, done, paused, cancelled, error, and a printer that stopped answering mid-print."""

    SOON = 10 * 60

    def __init__(self):
        self.ev = threading.Event()
        self.prev = None          # last state seen; None until the first status (no alerts on restart)
        self.file = None
        self.soon_sent = False
        self.lost_sent = False
        threading.Thread(target=self._run, daemon=True, name="notifier").start()

    def wake(self):
        self.ev.set()

    def _send(self, *a, **k):
        threading.Thread(target=hub_publish, args=a, kwargs=k, daemon=True).start()

    def _run(self):
        while True:
            self.ev.wait(15)
            self.ev.clear()
            try:
                self._check(PRINTER.status())
            except Exception as e:
                log("notifier:", e)

    def _check(self, s):
        printing = self.prev in ("printing", "paused")
        if not s.get("online"):
            # No answer for a while in the middle of a print: power cut, crash or network.
            if printing and not self.lost_sent and time.time() - PRINTER.at > 120:
                self.lost_sent = True
                self._send("offline", "alert", "⚠️ המדפסת לא עונה", "אין נתונים כבר 2 דקות באמצע הדפסה. כדאי לבדוק אותה.")
            return
        if self.lost_sent:
            self.lost_sent = False
            self._send("online", "info", "המדפסת חזרה לענות", f"מצב: {s.get('state')}", silent=True)

        state = s.get("state")
        if s.get("klipper") not in (None, "ready"):
            state = "error"
        name = s.get("name") or "ההדפסה"
        prev, self.prev = self.prev, state
        if prev is None:
            self.file = s.get("file")
            return
        new_file = s.get("file") != self.file
        self.file = s.get("file")

        if state == "printing" and (prev not in ("printing", "paused") or new_file):
            self.soon_sent = False
            extra = f" · משוער {hm(s.get('estimate'))}" if s.get("estimate") else ""
            self._send("started", "info", f"🖨️ התחילה הדפסה: {name}", f"{s.get('material') or ''}{extra}".strip(" ·"), silent=True)
        elif state == "printing" and prev == "paused":
            self._send("resumed", "info", f"▶️ ההדפסה ממשיכה: {name}", f"{s.get('progress', 0):.0f}% · נשארו {hm(s.get('remaining'))}", silent=True)
        elif state == "paused" and prev == "printing":
            why = s.get("message") or "ייתכן שנגמר הפילמנט או שמישהו לחץ השהיה."
            self._send("paused", "warn", f"⏸️ ההדפסה הושהתה: {name}", f"{s.get('progress', 0):.0f}% · {why}")
        elif state == "complete" and prev in ("printing", "paused"):
            g = f" · {s['filament_g']:.0f} g" if s.get("filament_g") else ""
            self._send("complete", "alert", f"✅ ההדפסה הסתיימה: {name}", f"לקח {hm(s.get('total_elapsed'))}{g}. אפשר להוריד מהמיטה.")
        elif state == "cancelled" and prev in ("printing", "paused"):
            self._send("cancelled", "warn", f"⏹️ ההדפסה בוטלה: {name}", f"נעצרה ב-{s.get('progress', 0):.0f}%")
        elif state == "error" and prev != "error":
            msg = s.get("message") or s.get("klipper_msg") or "Klipper דיווח על שגיאה"
            self._send("error", "alert", "⚠️ שגיאה במדפסת", msg)

        rem = s.get("remaining")
        if state == "printing" and not self.soon_sent and rem is not None and rem <= self.SOON and s.get("progress", 0) > 50:
            self.soon_sent = True
            self._send("soon", "info", f"⏳ עוד {hm(rem)}: {name}", f"{s.get('progress', 0):.0f}% · מסתיימת בערך ב-{time.strftime('%H:%M', time.localtime(s['eta']))}", tag="print-soon")


def hub_status():
    """GET /hub/v1/status: the line under the printer's tile in ASSAGA HUB."""
    s = PRINTER.status()
    if not s.get("online"):
        return {"summary": "כבויה או לא מחוברת", "level": "warn", "items": []}
    st = s.get("state")
    if st in ("printing", "paused"):
        head = "מושהית" if st == "paused" else f"{s.get('progress', 0):.0f}%"
        summary = f"{head} · נשאר {hm(s.get('remaining'))}"
        level = "warn" if st == "paused" else "ok"
    else:
        summary = {"complete": "סיימה · אפשר להוריד", "cancelled": "ההדפסה בוטלה", "error": "שגיאה"}.get(st, "פנויה")
        level = "alert" if st == "error" else "ok"
    items = [{"title": f"ראש {s['nozzle']['t']:.0f}°", "subtitle": f"יעד {s['nozzle']['target']:.0f}°", "state": "on" if s["nozzle"]["target"] else "off"},
             {"title": f"מיטה {s['bed']['t']:.0f}°", "subtitle": f"יעד {s['bed']['target']:.0f}°", "state": "on" if s["bed"]["target"] else "off"}]
    if s.get("name") and st in ("printing", "paused"):
        items.insert(0, {"title": s["name"], "subtitle": f"שכבה {s.get('layer') or '?'}/{s.get('layers') or '?'}", "state": "warn" if st == "paused" else "on"})
    return {"summary": summary, "level": level, "items": items}


NOTIFY = Notifier()


# ============================================================================ HTTP

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "printer-view"

    def log_message(self, fmt, *a):
        pass

    def _send(self, code, body, ctype, extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _json(self, obj):
        self._send(200, json.dumps(obj, ensure_ascii=False).encode(), "application/json; charset=utf-8")

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        path, _, query = self.path.partition("?")
        # mjpg_streamer-compatible URLs, so :19443 (KASPER CONTROL's printer page) can point here.
        if path == "/" and "action=stream" in query:
            return self._stream(lite="q=lite" in query)
        if path == "/" and "action=snapshot" in query:
            path = "/snapshot.jpg"
        if path in ("/", "/index.html"):
            with open(os.path.join(HERE, "index.html"), "rb") as f:
                body = f.read()
            self._send(200, body, "text/html; charset=utf-8", {
                "Content-Security-Policy": "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' blob: data:; connect-src 'self'; base-uri 'none'"})
        elif path == "/health":
            self._json({"ok": True, "printer": PRINTER.status().get("online"), "cam": CAM.state()})
        elif path == "/api/status":
            self._json(PRINTER.status())
        elif path == "/hub/v1/status":
            self._json(hub_status())
        elif path == "/hub/v1/manifest":
            self._json({"id": "printer", "name": "המדפסת", "version": "1.0", "actions": [],
                        "kinds": [{"id": k, "title": t} for k, t in (("complete", "הדפסה הסתיימה"), ("paused", "השהיה"),
                                  ("cancelled", "ביטול"), ("error", "שגיאה"), ("offline", "לא עונה"), ("soon", "עוד 10 דקות"),
                                  ("started", "התחלה"))]})
        elif path == "/api/history":
            with PRINTER.lock:
                self._json(list(PRINTER.history))
        elif path == "/api/thumb":
            t = PRINTER.thumb
            if not t:
                self._send(404, b"no thumbnail", "text/plain")
            else:
                self._send(200, t[0], t[1], {"Cache-Control": "max-age=300"})
        elif path == "/snapshot.jpg":
            CAM.want()
            with CAM.cond:
                CAM.cond.wait_for(lambda: CAM.frame is not None and time.time() - CAM.at < 5, timeout=8)
                f = CAM.frame
            if f:
                self._send(200, f, "image/jpeg")
            else:
                self._send(503, b"camera not available", "text/plain")
        elif path == "/stream":
            self._stream(lite="q=lite" in query)
        else:
            self._send(404, b"not found", "text/plain")

    def _stream(self, lite=False):
        """multipart/x-mixed-replace: always the newest frame, so a slow phone skips frames instead of lagging.
        ?q=lite = 640 px, 12 fps, more compression (mobile data)."""
        self.send_response(200)
        self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Accel-Buffering", "no")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        bus = CAM.bus(lite)
        with CAM.hd.cond:
            if lite:
                CAM.lite_viewers += 1
            else:
                CAM.viewers += 1
            CAM.hd.cond.notify_all()
        # Big socket buffer: a burst on the phone's side doesn't stall this thread.
        try:
            import socket
            self.connection.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 2 << 20)
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        last = -1
        try:
            while True:
                with bus.cond:
                    bus.cond.wait_for(lambda: bus.seq != last and bus.frame is not None, timeout=10)
                    frame, seq = bus.frame, bus.seq
                if frame is None or seq == last:
                    continue
                last = seq
                self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\nX-Seq: %d\r\n\r\n" % (len(frame), seq))
                self.wfile.write(frame)
                self.wfile.write(b"\r\n")
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, TimeoutError, OSError):
            pass
        finally:
            with CAM.hd.cond:
                if lite:
                    CAM.lite_viewers -= 1
                else:
                    CAM.viewers -= 1
            CAM.want()


class Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


if __name__ == "__main__":
    log(f"printer-view on http://{BIND}:{PORT}")
    Server((BIND, PORT), Handler).serve_forever()
