#!/bin/bash
# 播放器浮层回归：一次跑完 选集 / 音轨 / 字幕 / 媒体信息 / 暂停 / 返回
# 前提：App 已装、mock 服务在 8001、模拟器已起
# 关键：OSD 4 秒超时，所有遥控器按键间隔必须 < 1s，否则焦点状态丢失
set -u
ADB="../tools/android-sdk/platform-tools/adb.exe"
S="shots"
key() { $ADB shell input keyevent "$1"; sleep 0.45; }
shot() { $ADB exec-out screencap -p > "$S/$1.png"; }

$ADB shell am force-stop com.nexttv.tv
sleep 1
$ADB shell am start -n com.nexttv.tv/.MainActivity > /dev/null 2>&1
sleep 9

# 进搜索 → lldq → 首字母区第一张海报
$ADB shell input tap 1620 80; sleep 3
$ADB shell input tap 600 336; sleep 3
$ADB shell input text "lldq"; sleep 2
$ADB shell input tap 282 490; sleep 14
$ADB shell input tap 204 758; sleep 9
shot "w1_detail"

# 播放 → 选源抽屉 → 第一条 HLS
$ADB shell input tap 236 382; sleep 9
$ADB shell input tap 764 661; sleep 20
shot "w2_playing"

# 遥控器：DOWN 进按钮行 → RIGHT 到「选集」→ OK
key KEYCODE_DPAD_DOWN
key KEYCODE_DPAD_RIGHT
key KEYCODE_DPAD_CENTER
sleep 2
shot "w3_episodes"
key KEYCODE_BACK
sleep 2

# DOWN → RIGHT×4 到「音轨」→ OK（顺序：暂停/选集/倍速/画面/音轨）
key KEYCODE_DPAD_DOWN
key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT
key KEYCODE_DPAD_CENTER
sleep 2
shot "w4_audio"
key KEYCODE_BACK
sleep 2

# DOWN → RIGHT×5 到「字幕」→ OK
key KEYCODE_DPAD_DOWN
key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT
key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT
key KEYCODE_DPAD_CENTER
sleep 2
shot "w5_subtitle"
key KEYCODE_BACK
sleep 2

# DOWN → RIGHT×6 到「媒体信息」→ OK
key KEYCODE_DPAD_DOWN
key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT
key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT; key KEYCODE_DPAD_RIGHT
key KEYCODE_DPAD_CENTER
sleep 2
shot "w6_mediainfo"
key KEYCODE_BACK
sleep 2

# 回到第一个按钮（暂停）→ OK 暂停
key KEYCODE_DPAD_DOWN
key KEYCODE_DPAD_LEFT; key KEYCODE_DPAD_LEFT; key KEYCODE_DPAD_LEFT
key KEYCODE_DPAD_LEFT; key KEYCODE_DPAD_LEFT; key KEYCODE_DPAD_LEFT
key KEYCODE_DPAD_CENTER
sleep 2
shot "w7_paused"
echo "ALLDONE"
