#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""稳定的 N1 投屏启动器（scrcpy 包装 + 崩溃自动重启）。

## 为什么需要它

`烟雨OTA工具箱` 自带的投屏是直接调 scrcpy，用的是默认参数：

```
Renderer: direct3d11 / Interop: d3d11va / Video decoding: d3d11va
...
[FFmpeg] no frame!
Decoder 'video': could not send video packet: Invalid data found when processing input
Decoding (video) failed -> Decoder error
```

也就是**主机端用 D3D11VA 硬解**。N1 只有一路 Amlogic 硬编码器
（`OMX.amlogic.video.encoder.avc`），在下列时刻会吐出一个不完整的关键帧：

  * 系统的显示模式切换（进/出全屏播放、HDMI 分辨率变化）；
  * 编码器被别的硬解任务挤占（盒子上正在播视频时起投屏）；
  * 网络抖动导致 server 端丢包。

D3D11VA 遇到这种包会直接 `Invalid data found` 并让 scrcpy 退出 —— 工具箱看到
子进程没了，表现就是「投屏窗口闪一下就没了」。FFmpeg 的软解对这几种情况宽容得多，
所以本脚本固定 `--hwdec=disabled`，并在 scrcpy 退出后自动重启一次，避免一次偶发
坏帧就中断整场调试。

## 用法

```
python tools/mirror.py                     # 1280 宽 + 4M 码率 + 软件解码
python tools/mirror.py --size 1920 --bit-rate 8M
python tools/mirror.py --record shots/mirror/run.mp4   # 顺手录一份
python tools/mirror.py --no-restart        # 只启动一次（排障时用）
```

投屏窗口里照常可以用鼠标点（等价于遥控器的点击），方向键/回车也直接透传。

注意：scrcpy 在「不开窗口 + 不录像」时会把视频通路整个关掉（日志
`No video playback, no recording ... video disabled`），所以 --no-window 只适合
配合 --record 做压测，日常调试别加它。
"""

import argparse
import os
import shutil
import subprocess
import sys
import time

# 工具箱自带的 scrcpy 位置；找不到时再退回 PATH 里的 scrcpy
DEFAULT_CANDIDATES = [
    r"C:\Program Files\YanRainOTAToolBox\resources\scrcpy\scrcpy.exe",
    r"C:\Program Files\scrcpy\scrcpy.exe",
]


def find_scrcpy(explicit: str | None) -> str:
    if explicit:
        if os.path.isfile(explicit):
            return explicit
        sys.exit(f"指定的 scrcpy 不存在：{explicit}")
    for path in DEFAULT_CANDIDATES:
        if os.path.isfile(path):
            return path
    found = shutil.which("scrcpy")
    if found:
        return found
    sys.exit("找不到 scrcpy：用 --scrcpy 指定路径，或把 scrcpy 加进 PATH")


def build_args(scrcpy: str, args) -> list[str]:
    cmd = [
        scrcpy,
        # 固定 h264：N1 只有这一路硬件编码器；vp8 是软件编码，1080p 带不动
        "--video-codec=h264",
        # ★ 核心：禁用主机端硬件解码（默认 auto 会选 d3d11va）
        "--hwdec=disabled",
        # 1080p 全码率对 2GB 盒子的编码器是负担，也没有必要：调试用 1280 足够
        f"--max-size={args.size}",
        f"--video-bit-rate={args.bit_rate}",
        "--max-fps=30",
        # Android 9 没有音频采集，写不写都一样，显式关掉省一次协商
        "--no-audio",
        "--window-title=NextTV 调试投屏",
    ]
    # N1 的编码器是 `OMX.amlogic.video.encoder.avc`（--list-encoders 可核对）。
    # 换设备时用 --video-encoder 覆盖，传空串则让 scrcpy 自己挑。
    if args.video_encoder:
        cmd.append(f"--video-encoder={args.video_encoder}")
    if args.device:
        cmd += ["-s", args.device]
    if args.no_window:
        cmd.append("--no-window")
    if args.time_limit:
        cmd += [f"--time-limit={args.time_limit}"]
    if args.record:
        os.makedirs(os.path.dirname(os.path.abspath(args.record)), exist_ok=True)
        cmd += [f"--record={args.record}"]
    if args.extra:
        cmd += args.extra
    return cmd


def main() -> int:
    parser = argparse.ArgumentParser(description="N1 投屏（软件解码 + 自动重启）")
    parser.add_argument("--scrcpy", help="scrcpy.exe 路径")
    parser.add_argument("--device", default="192.168.1.45:5555", help="adb 序列号")
    parser.add_argument("--size", type=int, default=1280, help="最长边像素（默认 1280）")
    parser.add_argument("--bit-rate", default="4M", help="码率（默认 4M）")
    parser.add_argument(
        "--video-encoder",
        default="OMX.amlogic.video.encoder.avc",
        help="设备端编码器（N1 默认值；传空串让 scrcpy 自选）",
    )
    parser.add_argument("--record", help="同时录到 mp4")
    parser.add_argument("--time-limit", type=int, default=0, help="多少秒后自动退出（0=不限）")
    parser.add_argument("--no-window", action="store_true", help="不开窗口（只录/压测）")
    parser.add_argument("--no-restart", action="store_true", help="scrcpy 退出后不自动重启")
    parser.add_argument("--max-restarts", type=int, default=999, help="自动重启次数上限")
    parser.add_argument("--extra", nargs=argparse.REMAINDER, help="其余参数原样传给 scrcpy")
    args = parser.parse_args()

    scrcpy = find_scrcpy(args.scrcpy)
    cmd = build_args(scrcpy, args)
    print("[mirror] " + " ".join(f'"{c}"' if " " in c else c for c in cmd), flush=True)

    restarts = 0
    while True:
        started = time.time()
        code = subprocess.call(cmd)
        elapsed = time.time() - started
        # 正常退出（用户关窗口 / 到时间上限）
        if code == 0 or args.no_restart or restarts >= args.max_restarts:
            print(f"[mirror] scrcpy 退出 code={code} 运行 {elapsed:.1f}s", flush=True)
            return code
        restarts += 1
        print(
            f"[mirror] scrcpy 异常退出 code={code}（运行 {elapsed:.1f}s），"
            f"{restarts}/{args.max_restarts} 次重启…",
            flush=True,
        )
        time.sleep(1.5)


if __name__ == "__main__":
    sys.exit(main())
