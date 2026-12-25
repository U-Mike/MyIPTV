"""Nachgebildetes Android-Gerät für den Heimnetz-Abgleich (Antwort wie data/Sync.kt, nur Testdaten)."""
import json, socketserver, time
URL, USER = "http://127.0.0.1:8099", "test"
def jhash(s):
    h = 0
    for c in s: h = (31 * h + ord(c)) & 0xFFFFFFFF
    return str(h - (1 << 32) if h >> 31 else h)
HASH = jhash(f"XTREAM|{URL}|{USER}"); ZWEI = jhash(f"XTREAM|{URL}|zwei"); DREI = jhash(f"XTREAM|{URL}|drei"); N = [0]; T = int(time.time() * 1000)
def item(kind, id, name, folder=False): return {"kind": kind, "id": id, "name": name, "icon": "", "url": "", "folder": folder, "group": "1", "ext": "mp4", "rating": "7.3", "added": 0, "year": 0, "genre": ""}
LISTS = {"fav": {"LIVE:E:2": {"t": T, "on": True, "item": item("LIVE", "2", "DE: Probesender 2 HD")}}, "rec": {},
         "cont": {"MOVIE:E:1": {"t": T, "on": True, "item": item("MOVIE", "1", "(DE) Testfilm 1 - 2024"), "pos": 30000, "dur": 60000}},
         "hidden": {"LIVE": {"t": T, "ids": ["2"]}, "MOVIE": {"t": 0, "ids": []}, "SERIES": {"t": 0, "ids": []}}}
class H(socketserver.StreamRequestHandler):
    def handle(self):
        req = json.loads(self.rfile.readline()); N[0] += 1
        with open("abgleich.log", "a") as f: f.write(json.dumps(req, ensure_ascii=False) + "\n")
        o = {"app": "MyIPTV", "v": 1, "profiles": {HASH: LISTS} if HASH in req["profiles"] else {},
             "accounts": [{"name": "Vom Stick", "type": "XTREAM", "url": URL, "user": USER, "pass": "test", "t": T, "e": 0}] +
                         # ab der vierten Anfrage dort unter anderem Benutzer: darf hier trotzdem nicht zurückkommen
                         [{"name": "Zwei", "type": "XTREAM", "url": URL, "user": "drei" if N[0] > 3 else "zwei", "pass": "test", "t": T + N[0], "e": 0}],
             "removed": {ZWEI: int(time.time() * 1000)} if N[0] > 1 else {}, "moved": {ZWEI: {"to": DREI, "t": T + 9}} if N[0] > 3 else {}, "pin": {"h": "", "t": 0}, "share": {"k": "", "t": 0}}
        self.wfile.write((json.dumps(o) + "\n").encode())
socketserver.ThreadingTCPServer.allow_reuse_address = True
socketserver.ThreadingTCPServer(("0.0.0.0", 8098), H).serve_forever()
