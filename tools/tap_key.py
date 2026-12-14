# -*- coding: utf-8 -*-
"""从最新截图里扫描内置键盘的按键中心，按 (行, 列) 点击，避免手算坐标漂移。

用法：
    python tap_key.py shot.png 0 3      # 第 0 行第 3 列（q w e r ...）
    python tap_key.py shot.png --list   # 只打印扫描结果
"""
import subprocess
import sys

from PIL import Image

ADB = r"C:\Users\Administrator\WorkBuddy\2026-11-03-13-30-36\tools\android-sdk\platform-tools\adb.exe"


def runs_at(px, W, y, thr=35, minw=30):
    out, inr, st = [], False, 0
    for x in range(W):
        r, g, b = px[x, y]
        bright = (r + g + b) / 3 > thr
        if bright and not inr:
            st, inr = x, True
        elif not bright and inr:
            if x - st > minw:
                out.append((st, x - 1))
            inr = False
    if inr and W - st > minw:
        out.append((st, W - 1))
    return out


def scan(path):
    im = Image.open(path).convert("RGB")
    W, H = im.size
    px = im.load()
    rows = []
    prev = 0
    for y in range(430, H - 40, 3):
        n = len(runs_at(px, W, y))
        if n >= 5 and prev < 5:
            # 行起点：取该行的键中心，行中心 y 往下找 20px 稳定处
            cy = y + 18
            rows.append((cy, [(a + b) // 2 for a, b in runs_at(px, W, cy)]))
        prev = n
    return rows


def main():
    path = sys.argv[1]
    rows = scan(path)
    if len(sys.argv) == 2 or sys.argv[2] == "--list":
        for i, (y, xs) in enumerate(rows):
            print(i, "y=", y, "keys=", len(xs), xs)
        return
    r, c = int(sys.argv[2]), int(sys.argv[3])
    y, xs = rows[r]
    x = xs[c]
    print(f"tap row{r} col{c} -> ({x},{y})")
    subprocess.run([ADB, "shell", "input", "tap", str(x), str(y)], check=False)


if __name__ == "__main__":
    main()
