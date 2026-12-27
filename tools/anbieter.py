"""Nachgebildeter Xtream-Anbieter für den Probelauf im Simulator (nur Testdaten)."""
import datetime
import base64, json, os, re, sys, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse
b = lambda s: base64.b64encode(s.encode()).decode()
CAT = {"live": ["DE: Vollprogramme", "DE: Sport", "Adult 18+"], "vod": ["(DE) Filme - 2025", "(DE) Science-Fiction und Fantasy der 80er Jahre"], "series": ["Serien Deutsch"]}
LOG = open(f"anbieter{sys.argv[1]}.log", "w"); FILME = int(os.environ.get("FILME", "40"))
class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): LOG.write(f"{time.strftime('%X')} {self.command} {self.path} {self.headers.get('Range','')} {self.headers.get('User-Agent','')}\n"); LOG.flush()
    def js(self, o):
        d = json.dumps(o).encode()
        self.send_response(200); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(d))); self.end_headers(); self.wfile.write(d)
    def do_GET(self):
        u = urlparse(self.path); q = {k: v[0] for k, v in parse_qs(u.query).items()}; a = q.get("action")
        if u.path == "/player_api.php":
            if not a: return self.js({"user_info": {"auth": 1, "status": "Active", "exp_date": "1893456000", "active_cons": "0", "max_connections": "1"}})
            if m := re.match(r"get_(live|vod|series)_categories", a): return self.js([{"category_id": str(i), "category_name": n} for i, n in enumerate(CAT[m[1]], 1)])
            if a == "get_live_streams": return self.js([{"stream_id": i, "name": f"DE: Probesender {i} HD", "stream_icon": "", "category_id": "3" if i > 24 else "2" if i > 16 else "1"} for i in range(1, 27)] + [{"stream_id": 90 + n, "name": f"DE: NFL {n} - {t} ({(datetime.datetime.now() + datetime.timedelta(hours=h)):%d.%m %H:%M})", "stream_icon": "", "category_id": "2"} for n, t, h in ((1, "BEARS @ LIONS", 3), (2, "GERMAN BEARS @ LIONS", 3), (3, "CHIEFS @ EAGLES", 27), (4, "PITTSBURGH STEELERS @ KANSAS CITY CHIEFS WEEK 17 SUNDAY NIGHT GAME", 5))])
            if a == "get_vod_streams": return self.js([{"stream_id": i, "name": f"(DE) Testfilm {i} - {2000 + i % 25}", "stream_icon": "", "category_id": str(1 + i % 2), "container_extension": "mp4", "rating": 5 + i % 5, "added": str(1700000000 + i)} for i in range(1, FILME + 1)])
            if a == "get_series": return self.js([{"series_id": i, "name": f"Testserie {i}", "cover": "", "category_id": "1", "rating": "7", "last_modified": "1700000000"} for i in range(1, 9)])
            if a == "get_vod_info": return self.js({"info": {"plot": "Ein Testfilm mit einer längeren Beschreibung, damit die Infoseite etwas zu zeigen hat.", "genre": "Drama, Krimi", "director": "Erika Beispiel", "cast": "Max Muster, Eva Probe", "releasedate": "2024-05-01", "rating": "7.3", "duration_secs": 5400, "video": {"width": 1920, "height": 1080, "codec_name": "h264"}, "audio": {"codec_name": "ac3", "channels": 6}}, "movie_data": {}})
            if a == "get_series_info": return self.js({"info": {"plot": "Eine Testserie.", "genre": "Komödie", "cover": ""}, "episodes": {str(s): [{"id": f"{s}{e}", "episode_num": e, "title": f"Folge {e}", "container_extension": "mp4", "info": {}} for e in range(1, 7)] for s in (1, 2)}})
            if a == "get_short_epg":
                t = int(time.time()) // 3600 * 3600 - 1800; n = int(q["stream_id"]); out = []
                for k in range(int(q.get("limit", 4))):
                    d = 1800 * (1 + (n + k) % 4); out.append({"title": b(f"Sendung {k + 1}"), "description": b("Beschreibung der Sendung"), "start_timestamp": str(t), "stop_timestamp": str(t + d)}); t += d
                return self.js({"epg_listings": out})
        if u.path.startswith("/live/"):
            d = open("probe.ts", "rb").read()
            self.send_response(200); self.send_header("Content-Type", "video/mp2t"); self.send_header("Connection", "close"); self.end_headers()
            try:
                n = len(d) // 60 // 188 * 188                       # 60 s langer Film in Echtzeit, 3 s Vorsprung
                for k in range(61):
                    self.wfile.write(d[k * n:(k + 1) * n]); self.wfile.flush()
                    if k > 3: time.sleep(1)
            except OSError: pass
            self.close_connection = True; return
        if u.path.startswith("/movie/"):
            d = open("film.mp4", "rb").read(); r = re.match(r"bytes=(\d+)-(\d*)", self.headers.get("Range", "")); a, e = (int(r[1]), int(r[2] or len(d) - 1)) if r else (0, len(d) - 1)
            self.send_response(206 if r else 200); self.send_header("Content-Type", "video/mp4"); self.send_header("Accept-Ranges", "bytes"); self.send_header("Content-Length", str(e - a + 1))
            if r: self.send_header("Content-Range", f"bytes {a}-{e}/{len(d)}")
            self.end_headers()
            try:
                if u.path.endswith("/7.mp4") and FILME > 40: self.wfile.write(d[a:e + 1][:2000000]); self.wfile.flush(); time.sleep(40)
                self.wfile.write(d[a:e + 1])
            except OSError: pass
            return
        self.send_error(404)
ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
