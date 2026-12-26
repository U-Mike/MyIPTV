"""Nachgebildetes GitHub mit einem Fire TV Stick 4K, der Aufträge annimmt (Antworten wie ui/RecShare.kt, nur Testdaten)."""
import base64, hashlib, json, sys, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
acct = hashlib.sha256(b"127.0.0.1:8099|test").hexdigest()[:12]; acct2 = hashlib.sha256(b"127.0.0.1:8099|zwei").hexdigest()[:12]
now = lambda: int(time.time() * 1000)
def plan(pid, sid, ch, title, show, end): return {"pid": pid, "acct": acct, "sid": sid, "ch": ch, "title": title, "icon": "", "start": show - 60000, "end": end + 300000, "show": show, "showEnd": end}
D = 86400000
stick = {"app": "MyIPTV", "v": 2, "id": "stick4k", "name": "Fire TV Stick 4K", "accepts": True, "role": "all", "accts": [acct], "answers": [], "orders": [], "results": [], "dismissed": [], "t": now(),
         "plans": [plan(7, "3", "Probesender 3 HD", "Probesender 3 HD – Spielfilm (morgen)", now() + D, now() + D + 7200000),
                   plan(8, "4", "Probesender 4 HD", "Probesender 4 HD – Nur Frank (morgen)", now() + 2 * D, now() + 2 * D + 3600000) | {"acct": acct2, "own": acct2}],
         "missed": [{"id": "p:stick4k-1", "kind": "missed", "title": "Probesender 4 HD – Verpasst", "icon": "", "start": now() - D, "end": now() - D + 3600000, "why": "Das Gerät war zur Sendezeit aus.", "part": "", "own": acct}]}
if len(sys.argv) > 2:  # gerade läuft eine Aufnahme
    t = now() - 600000
    stick["rec"] = plan(55, "5", "Probesender 5 HD", "Probesender 5 HD – Krimi", t, t + 7200000) | {"rk": f"5@{t}"}
# gemeinsame Datei „listen“: ein Favorit und eine ausgeblendete Kategorie vom Stick; der erste Schreibversuch kollidiert
T = now()
def fav(i, n, on=True, t=T): return {"t": t, "on": on, "item": {"kind": "LIVE", "id": i, "name": n, "icon": "", "url": "", "folder": False, "group": "1", "ext": "", "rating": "", "added": 0, "year": 0, "genre": ""}}
lists = {"app": "MyIPTV", "v": 1, "fav": {"LIVE:E:2": fav("2", "Vom Stick")}, "hidden": {"LIVE": {"t": T, "ids": ["2"]}}}
kollision = [True]
files = {"listen/" + acct: json.dumps(lists).encode(), "stick4k": json.dumps(stick).encode()}
sha = lambda b: hashlib.sha1(b).hexdigest()
def name(p): return ("listen/" if "/listen/" in p else "") + p.split("geraete")[-1].split("listen")[-1].strip("/").removesuffix(".json")
class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def out(self, code, o):
        b = o if isinstance(o, bytes) else json.dumps(o).encode()
        self.send_response(code); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        n = name(self.path)
        if not n: return self.out(200, [{"name": k + ".json", "type": "file", "sha": sha(v)} for k, v in files.items() if "/" not in k])
        if n not in files: return self.out(404, {})
        self.out(200, files[n] if "raw" in self.headers.get("Accept", "") else {"sha": sha(files[n]), "size": len(files[n]), "content": base64.encodebytes(files[n]).decode()})
    def do_PUT(self):
        o = json.loads(self.rfile.read(int(self.headers["Content-Length"]))); n = name(self.path)
        if n.startswith("listen/") and n in files and kollision[0]:
            kollision[0] = False; d = json.loads(files[n]); d["fav"]["LIVE:E:3"] = fav("3", "Dazwischen", t=now()); files[n] = json.dumps(d).encode()
            print("LISTEN Kollision", flush=True); return self.out(409, {})
        if n in files and o.get("sha") != sha(files[n]): return self.out(409, {})
        files[n] = base64.b64decode(o["content"]); dev = json.loads(files[n])
        print("PUT", n, json.dumps(dev, ensure_ascii=False), flush=True)
        self.out(200, {"content": {"sha": sha(files[n])}})
        if n.startswith("listen/"): return
        for a in dev["orders"]:
            if a["dev"] != "stick4k" or any(r["oid"] == a["oid"] for r in stick["results"]): continue
            if a["do"] == "add": stick["plans"].append(plan(100 + len(stick["plans"]), a["sid"], a["ch"], a["title"], a["show"], a["showEnd"]))
            else: stick["plans"] = [p for p in stick["plans"] if not (p["pid"] == a["pid"] or (p["sid"], p["show"]) == (a["sid"], a["show"]))]
            stick["results"].append({"oid": a["oid"], "ok": True, "why": "", "pid": 0, "t": now()})
        for a in dev["answers"]:
            if a["dev"] == "stick4k" and a["do"] == "stop" and a["rk"] == stick.get("rec", {}).get("rk"): del stick["rec"]
        stick["t"] = now(); files["stick4k"] = json.dumps(stick).encode()
ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
