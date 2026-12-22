#!/usr/bin/env python3
"""Hält die Hilfe aktuell (läuft bei jedem Build, siehe .github/workflows/build.yml).

pruefen:     Jeder Eintrag der Einstellungen (MenuRow in showSettingsGroup/showSettings) muss mit seinem Namen in
             assets/hilfe.txt stehen und umgekehrt, und jedes Themen-Symbol muss es geben – sonst Abbruch.
neuerungen:  schreibt assets/neuerungen.txt aus den Commit-Texten der letzten Änderungen an der App.
"""
import os
import re
import subprocess
import sys

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
MAIN = os.path.join(ROOT, "app/src/main")


def pruefen():
    src = open(f"{MAIN}/java/de/myiptv/tv/ui/HomeActivity.kt", encoding="utf-8").read()
    a = src.index("private fun showSettings(")
    b = src.index("private fun androidMenu(")
    menu = set(re.findall(r'MenuRow\((?:MENU_\w+|-\d+), R\.drawable\.\w+, "([^"]+)"', src[a:b]))
    text = open(f"{MAIN}/assets/hilfe.txt", encoding="utf-8").read()
    lines = [z for z in text.splitlines() if not z.startswith("//")]
    hilfe = {m.group(1) for z in lines if (m := re.match(r"(?:\{\w+\} )?\[([^\]]+)\] \S", z))}
    fehler = [f"In der Hilfe fehlt der Menüeintrag „{t}“ (assets/hilfe.txt)" for t in sorted(menu - hilfe)]
    fehler += [f"Die Hilfe beschreibt „{t}“, das gibt es im Menü nicht mehr" for t in sorted(hilfe - menu)]
    for z in lines:
        if z.startswith("# ") and not os.path.isfile(f"{MAIN}/res/drawable/ic_m_{z.split('|')[-1].strip()}.xml"):
            fehler.append(f"Symbol fehlt: {z}")
    if len(menu) < 10:
        fehler.append("Menüeinträge nicht gefunden – Aufbau von showSettingsGroup geändert?")
    for f in fehler:
        print("e: Hilfe:", f)
    print(f"Hilfe geprüft: {len(menu)} Menüeinträge")
    return 1 if fehler else 0


def neuerungen():
    out = subprocess.run(
        ["git", "log", "-25", "--date=format:%d.%m.%Y", "--format=## %ad%n%B", "--", "app"],
        cwd=ROOT, capture_output=True, text=True, check=True,
    ).stdout
    zeilen = [z for z in out.splitlines() if z.strip() and not re.match(r"(Co-Authored-By|Claude-Session):", z)]
    with open(f"{MAIN}/assets/neuerungen.txt", "w", encoding="utf-8") as f:
        f.write("\n".join(zeilen) + "\n")
    print(f"Neuerungen: {sum(z.startswith('## ') for z in zeilen)} Einträge")
    return 0


sys.exit({"pruefen": pruefen, "neuerungen": neuerungen}[sys.argv[1]]())
