"""按文案点击：dump UI → 找 text 精确匹配 → tap 中心点。

用法：python tap_text.py "<文案>" [--index N] [--adb PATH] [--serial emulator-5554]
电视设置页左侧列表会随选中项滚动，写死坐标经常点错；这个脚本每次都重新取坐标。
"""
import re
import subprocess
import sys
import tempfile
import os

ADB = r"C:\Users\Administrator\WorkBuddy\2026-11-03-13-30-36\tools\android-sdk\platform-tools\adb.exe"
SERIAL = "emulator-5554"


def adb(*args, capture=False):
    cmd = [ADB, "-s", SERIAL, *args]
    if capture:
        return subprocess.run(cmd, capture_output=True, check=False).stdout
    return subprocess.run(cmd, check=False)


def main():
    if len(sys.argv) < 2:
        print("usage: tap_text.py <text> [index]")
        return 2
    want = sys.argv[1]
    idx = int(sys.argv[2]) if len(sys.argv) > 2 else 0

    adb("shell", "uiautomator", "dump", "/sdcard/_tap.xml")
    tmp = os.path.join(tempfile.gettempdir(), "_tap.xml")
    adb("pull", "/sdcard/_tap.xml", tmp)
    try:
        xml = open(tmp, encoding="utf-8").read()
    except OSError:
        print("dump failed")
        return 1

    hits = []
    for m in re.finditer(r'text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        if m.group(1).strip() == want:
            hits.append((int(m.group(2)), int(m.group(3)), int(m.group(4)), int(m.group(5))))
    if not hits:
        print(f"not found: {want}")
        return 3
    x1, y1, x2, y2 = hits[min(idx, len(hits) - 1)]
    cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
    adb("shell", "input", "tap", str(cx), str(cy))
    print(f"tap {want} at {cx},{cy}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
