#!/usr/bin/env python3
"""A fake Olympus camera for testing Om-Access without one.

It answers the same HTTP requests an OI.Share-era body does (get_caminfo, get_commandlist, switch_cammode,
get_imglist, get_thumbnail, get_resizeimg, exec_pwoff and the files under /DCIM), from a made-up card in sim/card/,
and does live view and shooting: switch_cammode?mode=rec, exec_takemisc startliveview (RTP frames over UDP),
exec_takemotion (touch AF, taking a picture onto the card), get_camprop / set_camprop.
Like a strict camera it refuses requests without OI.Share's User-Agent, so the app's requests are checked too, and
it won't list the card in shooting mode or shoot in playback mode.

    python3 sim/fake_camera.py [--port 8010] [--shots 40] [--slow 0]

--slow N adds N ms of delay per 64 KB, to feel more like the camera's Wi-Fi. Needs Pillow (pip install pillow).
"""
import argparse
import io
import os
import random
import re
import shutil
import socket
import struct
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
CARD = os.path.join(HERE, "card")
UA = "OI.Share v2"

COMMANDS = ["get_caminfo", "get_commandlist", "switch_cammode", "get_imglist", "get_thumbnail", "get_resizeimg",
            "exec_pwoff", "get_connectmode", "get_rsvimglist", "exec_takemisc", "exec_takemotion", "get_camprop",
            "set_camprop", "get_unusedcapacity"]
LIVE_SIZES = ["0320x0240", "0640x0480", "0800x0600"]

COM_PARAMS = {
    "exec_takemotion": ["assignafframe", "releaseafframe", "takeready", "starttake", "stoptake", "startmovietake",
                        "stopmovietake"],
    "exec_takemisc": ["startliveview", "stopliveview", "getrecview", "getlastjpg", "ctrlzoom"],
}

# the shooting settings, as an E-M1 describes them: [value, choices]; which can be set depends on the mode (settable)
PROPS = {
    "takemode": ["P", "iAuto P A S M ART movie"],
    "shutspeedvalue": ["1/250", '60" 30" 15" 8" 4" 2" 1" 1/2 1/4 1/8 1/15 1/30 1/60 1/125 1/250 1/500 1/1000 1/2000 '
                                '1/4000 1/8000'],
    "focalvalue": ["5.6", "2.8 3.2 3.5 4.0 4.5 5.0 5.6 6.3 7.1 8.0 9.0 10 11 13 14 16 18 20 22"],
    "isospeedvalue": ["Auto", "Auto Low 200 250 320 400 500 640 800 1000 1250 1600 2000 2500 3200 4000 5000 6400 "
                              "8000 10000 12800 16000 20000 25600"],
    "expcomp": ["0.0", " ".join("%+.1f" % (k / 3) if k else "0.0" for k in range(-9, 10))],
    "wbvalue": ["0", "0 18 16 17 20 35 64 23 256 257 258 259 512"],
    "touchactiveframe": ["0034x0102x0571x0274", ""],
}


DEFAULT_PROPS = {k: list(v) for k, v in PROPS.items()}


def settable(name):
    m = PROPS["takemode"][0]
    return {
        "takemode": True,
        "focalvalue": m in ("A", "M"),
        "shutspeedvalue": m in ("S", "M"),
        "expcomp": m in ("P", "A", "S", "movie"),
        "isospeedvalue": m != "iAuto",
        "wbvalue": m != "iAuto",
    }.get(name, False)


def desclist():
    out = ['<?xml version="1.0"?><desclist>']
    for name, (value, choices) in PROPS.items():
        out.append("<desc><propname>%s</propname><attribute>%s</attribute><value>%s</value>%s</desc>" % (
            name, "getset" if settable(name) else "get", esc(value), "<enum>%s</enum>" % esc(choices) if choices else ""))
    out.append("</desclist>")
    return "".join(out)


def esc(s):
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;")


class Live:
    """the live view: JPEG frames of a moving picture, cut into RTP packets, sent over UDP to the app's port"""
    thread = None
    stop = None

    @classmethod
    def start(cls, host, port, size):
        cls.halt()
        w, h = (int(v) for v in size.split("x"))
        frames = []
        boxed = []  # movie mode: the 16:9 picture between black bands, as the E-M1 seems to send it
        band = (h - w * 9 // 16) // 2
        for k in range(12):
            img = Image.new("RGB", (w, h), (30, 60, 90))
            dr = ImageDraw.Draw(img)
            for y in range(0, h, 16):
                dr.rectangle([0, y, w, y + 16], fill=(40 + y * 120 // h, 70 + y * 100 // h, 110))
            x = w * (0.2 + 0.6 * k / 11)
            dr.ellipse([x - h * .15, h * .35, x + h * .15, h * .65], outline=(255, 255, 255), width=max(2, w // 160))
            dr.text((8, 8), "LIVE %d" % k, fill=(255, 255, 255))
            out = io.BytesIO()
            img.save(out, "JPEG", quality=60)
            frames.append(out.getvalue())
            dr.rectangle([0, 0, w, band - 1], fill=(0, 0, 0))
            dr.rectangle([0, h - band, w, h], fill=(0, 0, 0))
            out = io.BytesIO()
            img.save(out, "JPEG", quality=60)
            boxed.append(out.getvalue())
        stop = threading.Event()
        cls.stop = stop

        def run():
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            seq = 0
            k = 0
            while not stop.is_set():
                f = (boxed if PROPS["takemode"][0] == "movie" or Handler.recording else frames)[k % len(frames)]
                chunks = [f[i:i + 1400] for i in range(0, len(f), 1400)]
                for j, c in enumerate(chunks):
                    first = j == 0
                    last = j == len(chunks) - 1
                    head = struct.pack(">BBHII", 0x80 | (0x10 if first else 0), (0x80 if last else 0) | 96, seq & 0xFFFF,
                                       k * 6000, 0x4F4C5931)
                    ext = struct.pack(">HH", 0x9060, 2) + struct.pack(">HHI", 1, 4, k) if first else b""
                    try:
                        s.sendto(head + ext + c, (host, port))
                    except OSError:
                        pass
                    seq += 1
                k += 1
                stop.wait(1 / 15)
            s.close()

        cls.thread = threading.Thread(target=run, daemon=True)
        cls.thread.start()

    @classmethod
    def halt(cls):
        if cls.stop:
            cls.stop.set()
            cls.stop = None


def fat_date(y, mo, d):
    return (y - 1980) << 9 | mo << 5 | d


def fat_time(h, mi, s):
    return h << 11 | mi << 5 | s // 2


def with_exif_preview(jpeg, img, orientation=1):
    """the JPEG as a camera writes it: an EXIF block first (APP1), holding a 160 x 120 preview in its IFD1 and in
    IFD0 the orientation (6 or 8: taken with the camera upright, the picture stored on its side)"""
    small = jpeg_bytes(img, 160, 75)
    # little-endian TIFF: IFD0 (one entry, orientation) points on to IFD1 (the preview's offset and length)
    ifd1 = 26
    data = 56
    tiff = b"II*\x00" + struct.pack("<I", 8)
    tiff += struct.pack("<H", 1) + struct.pack("<HHII", 0x0112, 3, 1, orientation) + struct.pack("<I", ifd1)
    tiff += struct.pack("<H", 2) + struct.pack("<HHII", 0x0201, 4, 1, data) + struct.pack("<HHII", 0x0202, 4, 1, len(small))
    tiff += struct.pack("<I", 0) + small
    app1 = b"Exif\x00\x00" + tiff
    rest = jpeg[2:]
    if rest[:2] == b"\xff\xe0":  # drop Pillow's JFIF block: a camera's file starts with its EXIF
        rest = rest[2 + struct.unpack(">H", rest[2:4])[0]:]
    return b"\xff\xd8\xff\xe1" + struct.pack(">H", len(app1) + 2) + app1 + rest


CARD_VERSION = os.path.join(CARD, ".v3")
# shots taken with the camera upright, and the orientation their EXIF gives (stored on their side, like a camera's)
UPRIGHT = {"PC110038": 6, "PC110035": 8}


def make_card(shots):
    """a card like the E-M1 writes: DCIM/100OLYMP and 101OLYMP, JPEGs, some RAW+JPEG pairs, a RAW alone, a video"""
    if os.path.isfile(CARD_VERSION):
        return
    shutil.rmtree(CARD, ignore_errors=True)
    rnd = random.Random(7)
    n = 0
    for folder in ("100OLYMP", "101OLYMP"):
        os.makedirs(os.path.join(CARD, "DCIM", folder))
    for i in range(shots):
        folder = "100OLYMP" if i < shots // 2 else "101OLYMP"
        base = "PC%02d%04d" % (10 + i // 20, i + 1)
        hue = rnd.random()
        turn = UPRIGHT.get(base, 1)
        size = (4608, 3456) if i == 0 else (1600, 1200)
        img = Image.new("RGB", size[::-1] if turn != 1 else size)
        dr = ImageDraw.Draw(img)
        w, h = img.size
        for y in range(0, h, 40):
            c = tuple(int(255 * v) for v in (hue, 0.3 + 0.6 * y / h, 1 - hue))
            dr.rectangle([0, y, w, y + 40], fill=c)
        dr.ellipse([w * .3, h * .3, w * .7, h * .7], outline=(255, 255, 255), width=12)
        dr.text((40, 40), base, fill=(255, 255, 255))
        if turn != 1:
            # drawn upright with an arrow pointing up, then laid on its side as the camera stores it
            dr.polygon([(w / 2, h * .08), (w * .38, h * .22), (w * .62, h * .22)], fill=(255, 255, 255))
            img = img.rotate(90 if turn == 6 else -90, expand=True)
        kind = "jpg" if i % 5 else ("pair" if i % 10 else "raw")
        if kind in ("jpg", "pair"):
            out = io.BytesIO()
            img.save(out, "JPEG", quality=88)
            with open(os.path.join(CARD, "DCIM", folder, base + ".JPG"), "wb") as f:
                f.write(with_exif_preview(out.getvalue(), img, turn))
        if kind in ("pair", "raw"):
            with open(os.path.join(CARD, "DCIM", folder, base + ".ORF"), "wb") as f:
                f.write(b"IIRO" + os.urandom(1_500_000))
            # a RAW's thumbnail comes from its embedded preview: keep one beside it, hidden from the listing
            img.save(os.path.join(CARD, "DCIM", folder, "." + base + ".preview.jpg"), quality=80)
        n += 1
    with open(os.path.join(CARD, "DCIM", "101OLYMP", "PC990001.MOV"), "wb") as f:
        f.write(os.urandom(3_000_000))
    Image.new("RGB", (640, 480), (40, 40, 40)).save(os.path.join(CARD, "DCIM", "101OLYMP", ".PC990001.preview.jpg"))
    open(CARD_VERSION, "w").close()


def stamp_of(name):
    """a made-up but steady date and time per file, newer for higher numbers"""
    num = int("".join(ch for ch in name if ch.isdigit())[-4:] or 0)
    return fat_date(2026, 12, min(28, 1 + num // 4)), fat_time(9 + num % 10, num % 60, (num * 7) % 60)


def listing(rel, cutoff=float("inf")):
    """the folder's listing; files written after [cutoff] (time.time()) left out"""
    path = os.path.join(CARD, rel.lstrip("/"))
    lines = ["VER_100"]
    for name in sorted(os.listdir(path)):
        if name.startswith("."):
            continue
        full = os.path.join(path, name)
        if not os.path.isdir(full) and os.path.getmtime(full) > cutoff:
            continue
        if os.path.isdir(full):
            d, t = fat_date(2026, 12, 1), 0
            lines.append("%s,%s,0,16,%d,%d" % (rel, name, d, t))
        else:
            d, t = stamp_of(name)
            lines.append("%s,%s,%d,0,%d,%d" % (rel, name, os.path.getsize(full), d, t))
    return "\r\n".join(lines) + "\r\n"


def preview_image(rel):
    path = os.path.join(CARD, rel.lstrip("/"))
    if rel.upper().endswith(".JPG"):
        return Image.open(path)
    d, b = os.path.split(path)
    return Image.open(os.path.join(d, "." + os.path.splitext(b)[0] + ".preview.jpg"))


def jpeg_bytes(img, long_side, q=85):
    img = img.copy()
    img.thumbnail((long_side, long_side))
    out = io.BytesIO()
    img.convert("RGB").save(out, "JPEG", quality=q)
    return out.getvalue()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    slow = 0
    # off: act like a camera without get_resizeimg (not in the command list, 404 if asked anyway)
    resize = True
    # off: answer 404 to every get_thumbnail.cgi, as the owner's E-M1 does
    thumbs = True
    # on: One-Time Wi-Fi mode, as the owner's E-M1 was in: the card is listed whole, but only the photos marked for
    # sharing (RESERVED, by name without extension) can be fetched; everything else answers 404
    onetime = False
    # "play" or "rec" (switch_cammode)
    mode = "play"
    lvqty = "0640x0480"
    taken = 0
    recording = False
    movietake = True
    # as the E-M1 seems to: playback lists the card as it was when playback began, less what was still being written
    # (the last second before); infinity until the first switch to playback
    play_since = float("inf")
    # ms get_caminfo.cgi waits before answering: a camera slow to turn up, for the search window's tests
    hang = 0
    RESERVED = ()

    def handle(self):
        try:
            super().handle()
        except (ConnectionResetError, BrokenPipeError):
            pass  # the app hung up on a kept-alive connection, or stopped a download: normal, as on a camera

    def log_message(self, fmt, *args):
        sys.stderr.write("cam: " + fmt % args + "\n")

    def send(self, code, body=b"", ctype="text/plain"):
        if isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.write_slow(body)

    def write_slow(self, body):
        for i in range(0, len(body), 65536):
            if self.slow:
                time.sleep(self.slow / 1000)
            self.wfile.write(body[i:i + 65536])

    def error(self):
        self.send(520, '<?xml version="1.0"?><error><code>1001</code></error>', "text/xml")

    def take(self):
        """a picture onto the card: a JPEG of the live view's moving picture, the newest file there"""
        Handler.taken += 1
        name = "PC18%04d.JPG" % (9000 + Handler.taken)
        img = Image.new("RGB", (1600, 1200), (200, 120, 40))
        ImageDraw.Draw(img).text((40, 40), name, fill=(255, 255, 255))
        out = io.BytesIO()
        img.save(out, "JPEG", quality=85)
        with open(os.path.join(CARD, "DCIM", "100OLYMP", name), "wb") as f:
            f.write(with_exif_preview(out.getvalue(), img))

    def do_POST(self):
        if self.headers.get("User-Agent") != UA:
            self.send(403, "user agent must be " + UA)
            return
        u = urllib.parse.urlsplit(self.path)
        q = dict(urllib.parse.parse_qsl(u.query))
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        m = re.search(r"<value>(.*?)</value>", body, re.S)
        name = q.get("propname")
        if u.path != "/set_camprop.cgi" or q.get("com") != "set" or Handler.mode != "rec" or not m or name not in PROPS:
            self.error()
            return
        value = m.group(1).replace("&quot;", '"').replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
        if not settable(name) or value not in PROPS[name][1].split():
            self.error()
            return
        PROPS[name][0] = value
        self.send(200)

    @staticmethod
    def reserved(name):
        return os.path.splitext(name)[0].upper() in (r.upper() for r in Handler.RESERVED)

    def do_GET(self):
        if self.headers.get("User-Agent") != UA:
            self.send(403, "user agent must be " + UA)
            return
        u = urllib.parse.urlsplit(self.path)
        q = dict(urllib.parse.parse_qsl(u.query))
        p = u.path
        try:
            if p == "/get_caminfo.cgi":
                if Handler.hang:
                    time.sleep(Handler.hang / 1000)
                self.send(200, '<?xml version="1.0"?><caminfo><model>E-M1</model></caminfo>', "text/xml")
            elif p == "/get_commandlist.cgi":
                def cgi(c):
                    if c == "switch_cammode":
                        return ('<cgi name="switch_cammode"><http_method type="get"><cmd1 name="mode"><param1 name="play"/>'
                                '<param1 name="rec"><cmd2 name="lvqty">' +
                                "".join('<param2 name="%s"/>' % s for s in LIVE_SIZES) +
                                '</cmd2></param1></cmd1></http_method></cgi>')
                    if c in COM_PARAMS:
                        # the com values, as the E-M1's list gives them (none of them records in photo modes)
                        return ('<cgi name="%s"><http_method type="get"><cmd1 name="com">' % c +
                                "".join('<param1 name="%s"/>' % v for v in COM_PARAMS[c]) + '</cmd1></http_method></cgi>')
                    return '<cgi name="%s"><http_method type="%s"/></cgi>' % (c, "post" if c == "set_camprop" else "get")
                body = '<?xml version="1.0"?><oishare><version>2.20</version>' + "".join(
                    cgi(c) for c in COMMANDS if Handler.resize or c != "get_resizeimg") + "</oishare>"
                self.send(200, body, "text/xml")
            elif p == "/switch_cammode.cgi":
                m = q.get("mode")
                if m == "rec" and q.get("lvqty", "0640x0480") in LIVE_SIZES:
                    Handler.mode = "rec"
                    Handler.lvqty = q.get("lvqty", "0640x0480")
                elif m == "play":
                    Live.halt()
                    if Handler.mode != "play":
                        Handler.play_since = time.time()
                    Handler.mode = "play"
                else:
                    self.error(); return
                self.send(200)
            elif p in ("/get_imglist.cgi", "/get_thumbnail.cgi", "/get_resizeimg.cgi") and Handler.mode != "play":
                self.error()  # the card can't be read in shooting mode
            elif p == "/exec_takemisc.cgi":
                com = q.get("com")
                if com == "startliveview" and Handler.mode == "rec" and q.get("port", "").isdigit():
                    Live.start(self.client_address[0], int(q["port"]), Handler.lvqty)
                elif com == "stopliveview":
                    Live.halt()
                else:
                    self.error(); return
                self.send(200)
            elif p == "/exec_takemotion.cgi":
                com = q.get("com")
                if Handler.mode != "rec":
                    self.error(); return
                if com == "startmovietake":
                    # the E-M1's record command: it answers in any mode but only records in movie mode (as the
                    # owner's E-M1 did: a 200 with nothing saved in A mode). /sim.cgi?movietake=0 makes it record
                    # nothing even there, to test the app's switch to starttake
                    if PROPS["takemode"][0] == "movie" and Handler.movietake:
                        Handler.recording = True
                    self.send(200)
                elif com in ("stoptake", "stopmovietake") and Handler.recording:
                    # the end of a movie: onto the card
                    Handler.recording = False
                    Handler.taken += 1
                    name = "PC18%04d.MOV" % (9000 + Handler.taken)
                    with open(os.path.join(CARD, "DCIM", "100OLYMP", name), "wb") as f:
                        f.write(os.urandom(400_000))
                    self.send(200)
                elif com in ("assignafframe", "releaseafframe", "stoptake", "stopmovietake"):
                    self.send(200)
                elif com == "takeready":
                    self.send(200, '<?xml version="1.0"?><response><affocus>ok</affocus><afframepoint>%s'
                                   '</afframepoint></response>' % q.get("point", "0320x0240"), "text/xml")
                elif com == "starttake" and PROPS["takemode"][0] == "movie":
                    # in movie mode the press starts recording, until stoptake
                    Handler.recording = True
                    self.send(200, '<?xml version="1.0"?><response><take>ok</take></response>', "text/xml")
                elif com == "starttake":
                    self.take()
                    self.send(200, '<?xml version="1.0"?><response><take>ok</take><affocus>ok</affocus></response>',
                              "text/xml")
                else:
                    self.error()
            elif p == "/get_camprop.cgi":
                if Handler.mode != "rec" or q.get("com") != "desc":
                    self.error(); return
                self.send(200, desclist(), "text/xml")
            elif p == "/get_connectmode.cgi":
                self.send(200, '<?xml version="1.0"?><connectmode>%s</connectmode>'
                          % ("onetime" if Handler.onetime else "private"), "text/xml")
            elif p == "/exec_pwoff.cgi":
                self.send(200)
            elif p == "/get_rsvimglist.cgi":
                lines = ["VER_100"]
                if Handler.onetime:
                    for ln in listing("/DCIM/100OLYMP").splitlines()[1:]:
                        if self.reserved(ln.split(",")[1]):
                            lines.append(ln)
                self.send(200, "\r\n".join(lines) + "\r\n")
            elif Handler.onetime and (p in ("/get_thumbnail.cgi", "/get_resizeimg.cgi") or p.upper().startswith(
                    "/DCIM/")) and not self.reserved(os.path.basename(q.get("DIR", p))):
                self.send(404)
            elif p == "/get_imglist.cgi":
                self.send(200, listing(q.get("DIR", "/DCIM"), Handler.play_since - 1.0))
            elif p == "/get_unusedcapacity.cgi":
                # free space on the card, in bytes: 8 GB less what the card holds (the real format isn't known; the
                # app only compares one answer with the next)
                used = sum(os.path.getsize(os.path.join(d, f)) for d, _, fs in os.walk(CARD) for f in fs)
                self.send(200, '<?xml version="1.0"?><unused>%d</unused>' % (8_000_000_000 - used), "text/xml")
            elif p == "/get_thumbnail.cgi":
                if not Handler.thumbs:
                    self.send(404)
                    return
                self.send(200, jpeg_bytes(preview_image(q["DIR"]), 160, 75), "image/jpeg")
            elif p == "/sim.cgi":
                # the tests' switches, not camera commands: /sim.cgi?resize=0|1, /sim.cgi?thumbs=0|1
                if "resize" in q:
                    Handler.resize = q["resize"] == "1"
                if "thumbs" in q:
                    Handler.thumbs = q["thumbs"] == "1"
                if "reset" in q:
                    # back to P mode and the first settings (the tests' starting point)
                    for k, v in DEFAULT_PROPS.items():
                        PROPS[k] = list(v)
                    Handler.recording = False
                    Handler.movietake = True
                if "movietake" in q:
                    Handler.movietake = q["movietake"] == "1"
                if "hang" in q:
                    Handler.hang = int(q["hang"])
                if "onetime" in q:
                    # /sim.cgi?onetime=1&reserved=P1010001,P1010002 (reserved left out: nothing marked)
                    Handler.onetime = q["onetime"] == "1"
                    Handler.RESERVED = tuple(n for n in q.get("reserved", "").split(",") if n)
                self.send(200)
            elif p == "/get_resizeimg.cgi":
                if not Handler.resize or q["DIR"].upper().endswith((".ORF", ".MOV")):
                    self.send(404)
                else:
                    self.send(200, jpeg_bytes(preview_image(q["DIR"]), int(q.get("size", 1024))), "image/jpeg")
            elif p.upper().startswith("/DCIM/"):
                full = os.path.join(CARD, urllib.parse.unquote(p).lstrip("/"))
                if not os.path.isfile(full) or os.path.basename(full).startswith("."):
                    self.send(404)
                    return
                with open(full, "rb") as f:
                    self.send(200, f.read(), "application/octet-stream")
            else:
                self.send(404)
        except (KeyError, FileNotFoundError):
            self.send(404)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8010)
    ap.add_argument("--shots", type=int, default=40)
    ap.add_argument("--slow", type=int, default=0)
    a = ap.parse_args()
    make_card(a.shots)
    # pictures taken in an earlier run go: each run starts from the same card
    for name in os.listdir(os.path.join(CARD, "DCIM", "100OLYMP")):
        if name.startswith("PC189"):
            os.remove(os.path.join(CARD, "DCIM", "100OLYMP", name))
    Handler.slow = a.slow
    srv = ThreadingHTTPServer(("127.0.0.1", a.port), Handler)
    print("fake camera on http://127.0.0.1:%d (card in %s)" % (a.port, CARD), flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
