"""Rechnet aus den Bildern der Android-App die Ebenen der Startseite für iOS (gleiches Verfahren wie SkyView.prepareLandscape)
und wandelt die Symbole (Android-Vektoren) in SVG um. Nur nach Änderungen an den Vorlagen neu laufen lassen:
python3 ios/tools/bilder.py"""
import glob, json, os, re, shutil
from collections import deque
import numpy as np
from PIL import Image
from scipy import ndimage as nd
import xml.etree.ElementTree as ET

R = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../")
RES = R + "app/src/main/res/"
OUT = R + "ios/MyIPTV/Himmel/"
ASSETS = R + "ios/MyIPTV/Assets.xcassets/"
LOW, HIGH, BRIDGE, MAST = 0, 1, 2, 3
LAMPS = [(174,530,HIGH),(298,530,HIGH),(361,531,HIGH),(394,530,HIGH),(298,572,LOW),(373,569,LOW),(483,562,LOW),(619,556,MAST),
         (744,554,LOW),(843,550,BRIDGE),(942,540,BRIDGE),(959,533,BRIDGE),(988,532,BRIDGE),(1011,531,BRIDGE),(1027,530,BRIDGE),
         (1065,525,BRIDGE),(1091,525,BRIDGE),(1116,523,BRIDGE),(1144,520,BRIDGE),(1168,520,BRIDGE),(1194,518,BRIDGE),(1229,517,BRIDGE)]


def lum(a): return (a[..., 0].astype(int) * 299 + a[..., 1].astype(int) * 587 + a[..., 2].astype(int) * 114) // 1000


# weitere Orte (SkyView.SCENES): Bilder „<ort>_<jahreszeit>.jpg“, Laternen von Hand, Bildmitte im Hochformat
SCENES = {"wehrsdorf": {"lamps": [], "focus": .36}}


def fenster(name):
    """Räume mit Scheiben aus assets/fenster.txt (gemeinsam mit Android, Aufbau steht dort): [(Deckkraft, dauernd, [(x0, y0, x1, y1)])]"""
    alle, jetzt = {}, None
    for z in open(R + "app/src/main/assets/fenster.txt", encoding="utf-8"):
        z = z.strip()
        if not z or z[0] == "#": continue
        if z[0] == "[": jetzt = alle.setdefault(z.strip("[] "), []); continue
        p = z.split(" ")
        jetzt.append((int(p[0].lstrip("*")), z[0] == "*", [tuple(map(int, b.split(","))) for b in p[1:]]))
    return alle.get(name, alle.get(name.split("_")[0], []))


def layers(name):
    scene = SCENES.get(name.split("_")[0])
    lampen = scene["lamps"] if scene else LAMPS
    px = np.asarray(Image.open(f"{RES}drawable-nodpi/{'' if scene else 'dresden_'}{name}.jpg").convert("RGB"))
    h, w, _ = px.shape
    limit = int(h * .62)
    black = px.max(2) <= 22
    black[limit:] = False
    lab, _ = nd.label(black)
    top = set(np.unique(lab[0])) - {0}
    sky = np.isin(lab, list(top))
    first = np.where((~sky[:limit]).any(0), (~sky[:limit]).argmax(0), limit)
    row = np.sort(first)[w // 2]
    # neue Orte: Lücken in Baumkronen reichen etwas unter die Horizontlinie
    if scene: row += 14
    for i, sl in enumerate(nd.find_objects(lab), 1):
        if i in top or sl is None: continue
        m = lab[sl] == i
        if sl[0].stop <= row and m.sum() >= 6: sky[sl] |= m
    lowest = np.sort(np.where(sky.any(0), h - 1 - sky[::-1].argmax(0), 0))
    horizon = (lowest[w // 2] + 2) / h
    # neue Orte mit schmaler Kante (1 statt 3 Punkte): dunkle, feine Turmspitzen würden sonst durchsichtig
    fein = bool(scene)
    band = nd.binary_dilation(sky, np.ones((3, 3) if fein else (7, 7))) & ~sky
    band[:3] = band[limit:] = False; band[:, :3] = band[:, w - 3:] = False
    l = lum(px); fixed = px.copy(); alpha = np.where(sky, 0, 255)
    solid = ~sky & ~band
    for y, x in zip(*np.nonzero(band)):
        dunn = 0  # haarfeine dunkle Teile (Stab der Wetterfahne) nur angedeutet statt schwarzer Punkte
        s = solid[y:y + 6, x - 2:x + 3]
        c = px[y:y + 6, x - 2:x + 3][s]
        if fein:
            s = solid[y - 2:y + 3, x - 2:x + 3]; c = px[y - 2:y + 3, x - 2:x + 3][s]
            if not len(c):  # nur wenige Punkte breit: der hellste in der Nähe
                n = px[y - 2:y + 3, x - 2:x + 3].reshape(-1, 3); c = n[[lum(n).argmax()]]
                dunn = 80
        elif not len(c):
            s = solid[max(0, y - 4):y + 5, max(0, x - 4):x + 5]; c = px[max(0, y - 4):y + 5, max(0, x - 4):x + 5][s]
            if not len(c): continue
        land = c.astype(int).sum(0) // len(c); ll = max(dunn, int(lum(land)))
        a = min(1, l[y, x] / max(1, ll))
        alpha[y, x] = int(a * 255)
        if a < .98 or l[y, x] > ll + 12: fixed[y, x] = land
    if fein:  # die äußersten drei Spalten haben keine Kantenrechnung: wie die vierte
        for a, b in ((slice(0, 3), 3), (slice(w - 3, w), w - 4)):
            fixed[:limit, a] = fixed[:limit, b][:, None]; alpha[:limit, a] = alpha[:limit, b][:, None]
    land = np.dstack([fixed, alpha.astype(np.uint8)]); land[alpha == 0] = 0

    rgb = land[..., :3].astype(int); l = lum(land); opaque = land[..., 3] >= 250
    mean = nd.uniform_filter(l.astype(float), 15, mode="constant") / np.maximum(1e-6, nd.uniform_filter(np.ones((h, w)), 15, mode="constant"))
    r, g, b = rgb[..., 0], rgb[..., 1], rgb[..., 2]
    lamps = np.zeros((h, w, 4), np.uint8); bridge = lamps.copy(); water = lamps.copy()
    wt = int(h * .79)
    m = opaque & (r > 150) & (r - b > 45) & (l - mean > 22); m[:wt] = False; m[:, int(w * .75):] = False
    water[m] = land[m]
    reach = np.zeros(w, int); shore = int(h * 625 / 756)
    for lx, ly, kind in lampen:
        cx, cy = lx, ly; br = kind == BRIDGE; t = bridge if br else lamps
        if kind != MAST:
            for dy in range(-4, 5):
                for dx in range(-4, 5):
                    if dx * dx + dy * dy > (4 if br else 16): continue
                    y, x = cy + dy, cx + dx
                    if opaque[y, x] and l[y, x] > 140 and r[y, x] > b[y, x] + 30:
                        t[y, x] = (*land[y, x, :3], 150 if br else 255)
        if br:
            if not t[cy, cx, 3]: t[cy, cx] = (255, 224, 160, 150)
        else:
            for dy in range(-2, 3):
                for dx in range(-2, 3):
                    if dx * dx + dy * dy <= 4 and not t[cy + dy, cx + dx, 3]:
                        t[cy + dy, cx + dx] = (255, 240, 200, 255) if dx == dy == 0 else (255, 200, 112, 255)
        sp = 1 if br else 3
        for x in range(cx - sp, cx + sp + 1): reach[x] = max(reach[x], h if lx < w / 2 else shore)
    water[np.arange(h)[:, None] >= reach[None]] = 0
    for x in range(w):
        col = water[:, x, 3] > 0; y = 0; kept = False
        while y < h:
            if not col[y]: y += 1; continue
            e = y
            while col[e + 1:e + 4].any(): e += 1
            if not kept and e - y + 1 >= 4: kept = True
            else: water[y:e + 1, x] = 0
            y = e + 1
    # Fenster: Scheiben hell, Sprossen (im Bild heller als das Glas) dunkler; hohe Kirchenfenster oben rund
    raeume = fenster(name) if scene else []
    for a, d, (x0, y0, x1, y1) in [(a, d, b) for a, d, bs in raeume for b in bs]:
        f = l[y0:y1, x0:x1]; lo, hi = int(f.min()), int(f.max())
        for y in range(y0, y1):
            for x in range(x0, x1):
                if y1 - y0 > 20 and y == y0 and x in (x0, x1 - 1): continue
                k = 1 if d else 1 - .5 * (l[y, x] - lo) / max(1, hi - lo)
                lamps[y, x] = (int(255 * k), int(188 * k), int(96 * k), a)
    # weicher Schein der Laternen (den der Fenster rechnet die App je Fenster, weil sie einzeln an- und ausgehen): 1/4 klein, dreimal Kastenfilter, verstärkt
    p = lamps.astype(float); p[..., :3] *= p[..., 3:] / 255
    s = p[:h // 4 * 4, :w // 4 * 4].reshape(h // 4, 4, w // 4, 4, 4).mean((1, 3))
    for _ in range(3): s = nd.uniform_filter(s, (7, 7, 1), mode="nearest")
    a = np.minimum(255, s[..., 3] * 6); k = 255 / np.maximum(1, s[..., 3:])
    glow = np.dstack([np.clip(s[..., :3] * k, 0, 255), a]).astype(np.uint8); glow[a < 1] = 0
    for n, i in (("land", land), ("lamps", lamps)) + (() if scene else (("water", water), ("bridge", bridge), ("glow", glow))):
        Image.fromarray(i).save(f"{OUT}{name}_{n}.png")
    line = np.where((land[..., 3] >= 64).any(0), (land[..., 3] >= 64).argmax(0), h) / h
    out = {"horizon": round(float(horizon), 5), "skyline": [round(float(v), 4) for v in line[::4]]}
    if scene:
        out["focus"] = scene["focus"]
        out["rooms"] = [{"steady": d, "alpha": round(a / 255, 2), "panes": [list(b) for b in bs]} for a, d, bs in raeume]
    return out


def icons():
    A = "{http://schemas.android.com/apk/res/android}"
    for f in glob.glob(RES + "drawable/ic_*.xml"):
        n = os.path.basename(f)[:-4]
        if n == "ic_launcher": continue
        v = ET.parse(f).getroot(); out = []
        for p in v.iter("path"):
            g = lambda k, d="": p.get(A + k, d)
            fill = "none" if g("fillColor").upper().startswith("#00") and len(g("fillColor")) == 9 else "#000"
            st = f' stroke="#000" stroke-width="{g("strokeWidth")}" stroke-linecap="{g("strokeLineCap", "butt")}"' if g("strokeColor") else ""
            rule = ' fill-rule="evenodd"' if g("fillType") == "evenOdd" else ""
            out.append(f'<path fill="{fill}"{rule}{st} d="{g("pathData")}"/>')
        w, h = v.get(A + "viewportWidth"), v.get(A + "viewportHeight")
        d = f"{ASSETS}{n}.imageset/"; os.makedirs(d, exist_ok=True)
        open(d + n + ".svg", "w").write(f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}">{"".join(out)}</svg>')
        json.dump({"images": [{"filename": n + ".svg", "idiom": "universal"}], "info": {"author": "xcode", "version": 1},
                   "properties": {"preserves-vector-representation": True, "template-rendering-intent": "template"}}, open(d + "Contents.json", "w"))


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    weitere = sorted(os.path.basename(f)[:-4] for o in SCENES for f in glob.glob(f"{RES}drawable-nodpi/{o}_*.jpg"))
    json.dump({n: layers(n) for n in ["spring", "summer", "autumn", "winter", "highland"] + weitere}, open(OUT + "himmel.json", "w"))
    icons()
    shutil.copy(RES + "drawable-nodpi/moon.jpg", OUT + "mond.jpg")
    for n in ("sternbilder.txt", "d3-celestial-LICENSE.txt"): shutil.copy(R + "app/src/main/assets/" + n, OUT + n)
