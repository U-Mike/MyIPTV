#!/usr/bin/env python3
"""Erzeugt res/values/farben.xml: die Farbskala für „Farbe der Auswahl“, „Hintergrundfarbe“ und „Rahmenfarbe“ (ui/Look.kt).

Je Feld der Skala ein kleines Design, das über das Design der Seite gelegt wird. Spalten = Farbton (36 in 10°-Schritten,
dazu Grau), Zeilen = Helligkeit von hell nach dunkel. Gerechnet wird mit der wahrgenommenen Helligkeit (Leuchtdichte),
nicht mit HSL-Helligkeit – so bleibt weiße Schrift auch auf Gelb und Grün lesbar. Nur nach Änderungen hier neu laufen
lassen: python3 tools/farben.py
"""
import colorsys
import os

HUES = 36
SEL = [.30, .24, .19, .145, .105, .07, .045]
BACK = [.11, .075, .05, .032, .02, .012, .006]
EDGE = [.85, .66, .48, .34, .22, .13, .07]
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../app/src/main/res/values/farben.xml")


def lum(rgb):
    r, g, b = (c / 12.92 if c <= .04045 else ((c + .055) / 1.055) ** 2.4 for c in rgb)
    return .2126 * r + .7152 * g + .0722 * b


def color(hue, sat, target, alpha=0xFF):
    lo, hi = 0.0, 1.0
    for _ in range(40):
        mid = (lo + hi) / 2
        if lum(colorsys.hls_to_rgb(hue % 1, mid, sat)) < target:
            lo = mid
        else:
            hi = mid
    r, g, b = (round(c * 255) for c in colorsys.hls_to_rgb(hue % 1, lo, sat))
    return f"#{alpha:02X}{r:02X}{g:02X}{b:02X}"


def pastel(hue, colored):
    """helle Fassung für Schrift auf dunklem Grund (wie das bisherige Hellblau)"""
    r, g, b = (round(c * 255) for c in colorsys.hls_to_rgb(hue, .8, .95 if colored else 0))
    return f"#FF{r:02X}{g:02X}{b:02X}"


def cells(rows):
    for t in rows:
        for h in range(HUES):
            yield h / HUES, True, t
        yield 0, False, t


def main():
    x = ['<?xml version="1.0" encoding="utf-8"?>', "<!-- erzeugt von tools/farben.py – nicht von Hand ändern -->", "<resources>"]
    n = 0
    for i, (h, c, t) in enumerate(cells(SEL)):
        s = .82 if c else 0
        x.append(f'<style name="Sel{i:03d}"><item name="selStart">{color(h, s, t * 1.4, 0xE6)}</item>'
                 f'<item name="selEnd">{color(h, s, t * .68, 0xD9)}</item><item name="selSolid">{color(h, s, t)}</item>'
                 f'<item name="selText">{pastel(h, c)}</item></style>')
        n = i + 1
    for i, (h, c, t) in enumerate(cells(BACK)):
        s = .58 if c else 0
        v = {
            "bgPageStart": color(h, s, t * .3), "bgPageCenter": color(h, s, t), "bgPageEnd": color(h + .04, s, t * 1.05),
            "bgMenuStart": color(h, s, t * 1.3, 0xE0), "bgMenuEnd": color(h + .04, s, t * .9, 0xE0),
            "bgInfoStart": color(h, s, t * 1.6, 0xA6), "bgInfoEnd": color(h, s, t * .5, 0xA6),
            "bgToastStart": color(h, s, t * 1.7, 0xD9), "bgToastEnd": color(h, s, t * .45, 0xCC),
            "bgPanelStart": color(h, s, t * .95, 0xB3), "bgPanelEnd": color(h, s, t * .45, 0x99),
        }
        x.append(f'<style name="Back{i:03d}">' + "".join(f'<item name="{k}">{c}</item>' for k, c in v.items()) + "</style>")
    for i, (h, c, t) in enumerate(cells(EDGE)):
        s = .85 if c else 0
        x.append(f'<style name="Edge{i:03d}"><item name="edgeFocus">{color(h, s, t)}</item>'
                 f'<item name="edgeStrong">{color(h, s, t, 0xCC)}</item><item name="edgeSoft">{color(h, s, t, 0x99)}</item></style>')
    for name, p in (("sel_styles", "Sel"), ("back_styles", "Back"), ("edge_styles", "Edge")):
        x.append(f'<array name="{name}">' + "".join(f"<item>@style/{p}{i:03d}</item>" for i in range(n)) + "</array>")
    x.append("</resources>")
    with open(OUT, "w", encoding="utf-8") as f:
        f.write("\n".join(x) + "\n")
    print(n, "Farben je Skala")


main()
