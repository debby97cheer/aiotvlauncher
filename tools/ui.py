# -*- coding: utf-8 -*-
"""TV 模拟器 UI 驱动小工具（调试 NextTV 时反复用）。

子命令：
  shot <名字>            截图到 tmp_shots/<名字>.png
  dump                   打印当前界面所有可点/带文字的节点
  tap "<文本>"           点第一个 text 或 content-desc 命中（含子串）的节点
  tapxy X Y              按坐标点
  text "<内容>"          输入文本（空格转 %s）
  key <键名>             BACK / HOME / ENTER / DPAD_DOWN …
  wait <秒>              等待
  shot+                  截图 + dump 一起（排查时最省事）
"""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ADB = os.path.join(ROOT, "..", "tools", "android-sdk", "platform-tools", "adb.exe")
SHOTS = os.path.join(ROOT, "..", "tmp_shots")


def adb(*args, timeout=60):
    return subprocess.run([ADB, *args], capture_output=True, text=True,
                          encoding="utf-8", errors="replace", timeout=timeout)


def dump_xml():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    adb("pull", "/sdcard/ui.xml", os.path.join(SHOTS, "ui.xml"))
    path = os.path.join(SHOTS, "ui.xml")
    for _ in range(3):
        try:
            return ET.parse(path).getroot()
        except Exception:
            time.sleep(0.3)
    return None


def nodes(root):
    out = []

    def walk(n):
        a = n.attrib
        text = (a.get("text") or "").strip()
        desc = (a.get("content-desc") or "").strip()
        if text or desc:
            out.append({
                "text": text, "desc": desc, "cls": a.get("class", ""),
                "bounds": a.get("bounds", ""), "clickable": a.get("clickable") == "true",
            })
        for c in n:
            walk(c)

    if root is not None:
        walk(root)
    return out


def center(bounds):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds or "")
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else "dump"
    os.makedirs(SHOTS, exist_ok=True)

    if cmd == "shot":
        name = sys.argv[2] if len(sys.argv) > 2 else f"shot_{int(time.time())}"
        adb("shell", "screencap", "-p", "/sdcard/s.png")
        adb("pull", "/sdcard/s.png", os.path.join(SHOTS, name + ".png"))
        print(os.path.join(SHOTS, name + ".png"))
    elif cmd == "dump":
        for n in nodes(dump_xml()):
            tag = "·"
            print(f"{tag} {n['bounds']:24s} {'[可点]' if n['clickable'] else '      '} "
                  f"{n['text'] or n['desc']}")
    elif cmd == "tap":
        needle = sys.argv[2]
        all_nodes = nodes(dump_xml())
        # 先精确、再前缀、最后子串 —— 否则点「保存」会命中「留空并保存可清除搜索」这种说明文字
        hit = [n for n in all_nodes if n["text"] == needle or n["desc"] == needle]
        if not hit:
            hit = [n for n in all_nodes if (n["text"] or n["desc"]).startswith(needle)]
        if not hit:
            hit = [n for n in all_nodes if needle in n["text"] or needle in n["desc"]]
        if not hit:
            print(f"没找到：{needle}")
            sys.exit(1)
        xy = center(hit[0]["bounds"])
        adb("shell", "input", "tap", str(xy[0]), str(xy[1]))
        print(f"tap {needle} @ {xy}")
    elif cmd == "tapxy":
        adb("shell", "input", "tap", sys.argv[2], sys.argv[3])
    elif cmd == "text":
        adb("shell", "input", "text", sys.argv[2].replace(" ", "%s"))
    elif cmd == "key":
        adb("shell", "input", "keyevent", sys.argv[2])
    elif cmd == "wait":
        time.sleep(float(sys.argv[2]))
    elif cmd == "waitfor":
        needle = sys.argv[2]
        limit = float(sys.argv[3]) if len(sys.argv) > 3 else 20.0
        waited = 0.0
        while waited < limit:
            if any(needle in (n["text"] + n["desc"]) for n in nodes(dump_xml())):
                print(f"出现：{needle}（{waited:.1f}s）")
                break
            time.sleep(1.0)
            waited += 1.0
        else:
            print(f"超时未见：{needle}")
            sys.exit(1)
    elif cmd == "shot+":
        name = sys.argv[2] if len(sys.argv) > 2 else f"shot_{int(time.time())}"
        adb("shell", "screencap", "-p", "/sdcard/s.png")
        adb("pull", "/sdcard/s.png", os.path.join(SHOTS, name + ".png"))
        print("==", name)
        for n in nodes(dump_xml()):
            print(f"{n['bounds']:24s} {'[可点]' if n['clickable'] else '      '} {n['text'] or n['desc']}")
    else:
        print(__doc__)


if __name__ == "__main__":
    main()
