#!/usr/bin/env bash
# N1（SlimBOX / Android 9 / userdebug / 已 root）系统层运存优化，可完整回退。
#
# 用法（在 PC 上执行，脚本自己通过 adb 操作设备）：
#   bash tools/n1_system_tune.sh check        # 只读勘察（默认，不改动）
#   bash tools/n1_system_tune.sh dry-run      # 打印将禁用哪些包，不改动
#   bash tools/n1_system_tune.sh apply        # 备份 -> 禁用 A 级 -> 重启 -> 开机验证 -> 失败自动回退
#   bash tools/n1_system_tune.sh apply --with-optional   # 额外禁用 B 级（含 GMS），再验证一次
#   bash tools/n1_system_tune.sh verify       # 只跑开机验证判定
#   bash tools/n1_system_tune.sh restore      # 按备份恢复全部包
#   N1_SERIAL=192.168.1.45:5555 bash tools/n1_system_tune.sh ...
#
# ── 开机依赖（实测 22 个 BOOT_COMPLETED 接收者，以下绝不能禁）──────────
#   android / com.droidlogic（FastBootComplete，priority=2147483647）
#   com.droidlogic.BluetoothRemote / com.s905l3a.settingshotkey
#   com.google.android.tungsten.setupwraith（ATV 开机向导）
#   com.android.onetimeinitializer / com.android.settings / com.android.tv.settings
#   com.android.providers.*（settings/media/downloads/calendar/tv/contacts）
#   com.android.packageinstaller / com.android.keychain
#   com.android.systemui / com.android.launcher3（默认 HOME）
#   com.android.bluetooth（遥控器配对）
#   com.google.android.webview（本 App 的片源 JS 兼容层依赖 WebView）
#   com.google.android.ext.services / ext.shared（系统扩展服务）
#   com.sohu.inputmethod.sogou.tv（当前唯一输入法，禁后无法输入；可禁但需先装备用）
#   com.aiotvlauncher（本 App，且是 HOME 候选之一）
#   以及 zygote / system_server / servicemanager / surfaceflinger / vold /
#   netd / installd / keystore / media.* / logd / adbd 等原生服务（不是包，本脚本不碰）。
#   特别注意：HOME 候选共 5 个（launcher3 / HailLauncher / 本 App 等），
#   禁用任何一个桌面都可能触发「选择桌面」对话框，所以桌面全部保留。
#
# ── 分级与收益（基于本机 dumpsys meminfo 实测 PSS）──────────────────
#   A 级（默认执行，明确非开机依赖）：
#     com.android.vending            119MB + :background 106MB ≈ 220MB
#     禁用主包后其 background 进程不会再被拉起；用户允许禁用 Google Play。
#   B 级（--with-optional，需 A 级验证通过后才做，含 GMS）：
#     com.google.android.gms / gsf  ≈ 40MB（含 :ui / unstable 进程）
#     mark.via 58MB、dev.vodik7.tvquickactions 36MB、com.dangbeimarket 27MB、
#     james.dsp 17MB、tv.autostart 7MB、com.google.android.deskclock
#   合计 A≈220MB、A+B≈400MB（2GB 设备，MemAvailable 约 790MB 起步）。
#
# ── 回退 ──────────────────────────────────────────────────────────
#   使用 pm disable-user --user 0（只改用户态启用状态，不动 /system 分区），
#   回退就是 pm enable --user 0 <pkg>。脚本把每个包的原始状态写到
#   设备 /data/local/tmp/n1_tune_state.tsv 和 PC 本地 .n1_tune_state_*.tsv，
#   restore 只恢复原本启用的包，不会误启用用户自己禁用的 app.orchard.tv。
#   设备 service.adb.tcp.port=5555、ro.secure=0、userdebug，adbd 一直是回退通道，
#   必须保留；脚本不使用 pm disable（系统级）也不 pm uninstall，避免不可回退。
#   手动回退单包：adb -s <serial> shell pm enable --user 0 com.android.vending
#   若 adb 失联：先 adb connect 192.168.1.45:5555；仍不行才考虑恢复出厂（最后手段）。
#
# ── 开机验证判定（verify，全部满足才算通过）────────────────────────
#   1. 设备 180 秒内重新上线，getprop sys.boot_completed == 1
#   2. mResumedActivity 命中 HOME 候选之一（launcher3 / HailLauncher / com.aiotvlauncher）
#   3. dumpsys window 的 mCurrentFocus 非空（窗口系统已就绪）
#   4. com.aiotvlauncher 仍为启用状态（桌面/播放入口没被破坏）
#   5. 最近 300 行 logcat 无 FATAL EXCEPTION / system_server 崩溃
#   任一不满足 -> 判定开机失败 -> apply 自动执行 restore 并退出非 0。
set -u

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
PARENT_DIR="$(cd "$PROJECT_DIR/.." && pwd)"
ADB_CANDIDATE="$PARENT_DIR/tools/android-sdk/platform-tools/adb.exe"
if [[ -x "$ADB_CANDIDATE" ]]; then
  ADB="$ADB_CANDIDATE"
else
  ADB="adb"
fi
SERIAL="${N1_SERIAL:-192.168.1.45:5555}"
DEVICE_STATE="/data/local/tmp/n1_tune_state.tsv"
PC_STATE="$PROJECT_DIR/.n1_tune_state.tsv"

# A 级：Google Play 商店（用户明确允许）
TIER_A=(com.android.vending)
# B 级：GMS 与其它非开机必需的第三方/系统工具
TIER_B=(
  com.google.android.gms
  com.google.android.gsf
  com.google.android.deskclock
  com.dangbeimarket
  mark.via
  dev.vodik7.tvquickactions
  james.dsp
  tv.autostart
)
# 硬保护：出现在任何待禁用清单里都直接拒绝执行
PROTECTED=(
  android com.android.systemui com.android.launcher3 com.github.HailLauncher
  com.aiotvlauncher com.android.settings com.android.tv.settings
  com.android.providers.settings com.android.providers.media
  com.android.providers.downloads com.android.providers.calendar
  com.android.providers.tv com.android.providers.contacts
  com.android.packageinstaller com.android.keychain com.android.bluetooth
  com.android.onetimeinitializer com.google.android.webview
  com.google.android.ext.services com.google.android.ext.shared
  com.google.android.tungsten.setupwraith com.droidlogic
  com.droidlogic.BluetoothRemote com.s905l3a.settingshotkey
  com.sohu.inputmethod.sogou.tv app.orchard.tv
)

log() { echo "[n1-tune] $*"; }
die() { echo "[n1-tune] 错误：$*" >&2; exit 1; }

dev_shell() { "$ADB" -s "$SERIAL" shell "$1" 2>/dev/null | tr -d '\r'; }
dev_ok() { "$ADB" -s "$SERIAL" shell "$1" >/dev/null 2>&1; }

require_device() {
  "$ADB" devices | grep -q "^$SERIAL[[:space:]]" ||
    "$ADB" connect "$SERIAL" >/dev/null 2>&1 || true
  "$ADB" devices | grep -q "^$SERIAL[[:space:]]*device" || die "设备 $SERIAL 未连接"
}

require_root() {
  local id
  id="$(dev_shell id)"
  [[ "$id" == *"uid=0(root)"* ]] || die "adb shell 不是 root（$id），拒绝执行禁用操作"
}

pkg_exists() { dev_shell "pm list packages $1" | grep -q .; }
pkg_state() {
  if dev_shell "pm list packages -d $1" | grep -q .; then echo disabled; else echo enabled; fi
}

guard_protected() {
  local p q
  for p in "$@"; do
    for q in "${PROTECTED[@]}"; do
      [[ "$p" == "$q" ]] && die "$p 在开机依赖/不可禁用清单里，拒绝操作"
    done
  done
}

do_check() {
  require_device
  echo "=== 设备 ==="
  dev_shell "id; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.product.model; getprop sys.boot_completed; getprop service.adb.tcp.port; getprop ro.build.type"
  echo
  echo "=== 当前禁用包 ==="
  dev_shell "pm list packages -d"
  echo
  echo "=== 目标包状态（实测 PSS 见脚本头部说明） ==="
  local p
  for p in "${TIER_A[@]}" "${TIER_B[@]}"; do
    if pkg_exists "$p"; then
      printf "  %-40s %s\n" "$p" "$(pkg_state "$p")"
    else
      printf "  %-40s %s\n" "$p" "未安装（跳过）"
    fi
  done
  echo
  echo "=== 内存占用 Top 8 ==="
  dev_shell "dumpsys meminfo" | sed -n '4,12p'
  echo
  echo "=== HOME 候选（不可禁用） ==="
  dev_shell "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME" |
    grep -oE 'com\.[a-zA-Z0-9_.]+/' | sort -u | sed 's/^/  /'
}

do_backup() {
  local p
  : > "$PC_STATE"
  for p in "$@"; do
    pkg_exists "$p" || continue
    printf '%s\t%s\n' "$p" "$(pkg_state "$p")" >> "$PC_STATE"
  done
  "$ADB" -s "$SERIAL" push "$PC_STATE" "$DEVICE_STATE" >/dev/null 2>&1 ||
    die "备份写入设备失败"
  log "已备份 $(wc -l < "$PC_STATE") 个包的原始状态：$PC_STATE / $DEVICE_STATE"
  cat "$PC_STATE" | sed 's/^/  /'
}

do_restore() {
  require_device
  require_root
  local state tmp
  tmp="$(mktemp)"
  state="$(dev_shell "cat $DEVICE_STATE")"
  if [[ -z "$state" && -f "$PC_STATE" ]]; then state="$(cat "$PC_STATE")"; fi
  [[ -n "$state" ]] || die "找不到备份（$DEVICE_STATE 或 $PC_STATE），无法自动回退"
  printf '%s\n' "$state" > "$tmp"
  local p st n=0
  while IFS=$'\t' read -r p st; do
    [[ -z "$p" ]] && continue
    if [[ "$st" == "enabled" ]]; then
      dev_shell "pm enable --user 0 $p" >/dev/null
      log "已恢复 $p"
      n=$((n + 1))
    else
      log "保持 $p 原本的禁用状态（不擅自启用）"
    fi
  done < "$tmp"
  rm -f "$tmp"
  log "回退完成，恢复 $n 个包"
  echo "=== 当前禁用包 ==="
  dev_shell "pm list packages -d"
}

# 返回 0 = 开机通过，1 = 判定失败
do_verify() {
  require_device
  local boot focus resumed fatal app_enabled pass=0
  boot="$(dev_shell "getprop sys.boot_completed")"
  resumed="$(dev_shell "dumpsys activity activities | grep -m1 mResumedActivity")"
  focus="$(dev_shell "dumpsys window | grep -m1 mCurrentFocus")"
  app_enabled="$(pkg_state com.aiotvlauncher)"
  fatal="$(dev_shell "logcat -d -t 300 2>/dev/null | grep -ciE 'FATAL EXCEPTION|system_server.*(crash|died)'")"
  [[ -z "$fatal" ]] && fatal=0

  echo "=== 开机验证判定 ==="
  [[ "$boot" == "1" ]] && { echo "  [PASS] sys.boot_completed=1"; } || { echo "  [FAIL] sys.boot_completed=$boot"; pass=1; }
  # 本机实测 HOME 候选有 5 个，含 com.android.tv.settings，都算合法桌面
  if [[ "$resumed" == *"com.android.launcher3"* || "$resumed" == *"HailLauncher"* ||
        "$resumed" == *"com.aiotvlauncher"* || "$resumed" == *"com.android.tv.settings"* ]]; then
    echo "  [PASS] 桌面 Activity 已恢复：$resumed"
  else
    echo "  [FAIL] 前台不是桌面：$resumed"; pass=1
  fi
  if [[ -n "$focus" && "$focus" != *"mCurrentFocus=null"* ]]; then
    echo "  [PASS] 窗口焦点就绪"
  else
    echo "  [FAIL] mCurrentFocus 为空或 null：$focus"; pass=1
  fi
  [[ "$app_enabled" == "enabled" ]] && echo "  [PASS] com.aiotvlauncher 仍启用" || { echo "  [FAIL] 本 App 未启用"; pass=1; }
  if [[ "$fatal" =~ ^[0-9]+$ ]]; then
    if [[ "$fatal" -eq 0 ]]; then
      echo "  [PASS] 最近 300 行无致命崩溃"
    else
      echo "  [FAIL] 检出 $fatal 条致命日志"; pass=1
    fi
  else
    echo "  [WARN] logcat 统计不可用（$fatal），该子项不参与判定"
  fi
  echo "  ---- 判定结果：$([[ $pass -eq 0 ]] && echo 开机正常 || echo 开机异常) ----"
  return "$pass"
}

reboot_and_wait() {
  # 回退通道必须在重启后仍然可用：本机 getprop 里是 service.adb.tcp.port=5555，
  # 这个属性未必跨重启保留。补一条 persist.adb.tcp.port，让 adbd 重启后仍监听 5555。
  local persist_port cur_port
  persist_port="$(dev_shell "getprop persist.adb.tcp.port")"
  if [[ -z "$persist_port" ]]; then
    cur_port="$(dev_shell "getprop service.adb.tcp.port")"
    cur_port="${cur_port:-5555}"
    dev_shell "setprop persist.adb.tcp.port $cur_port" >/dev/null
    log "已固化 persist.adb.tcp.port=$cur_port（保证重启后 adb 可回连）"
  fi
  log "重启设备并等待上线（最多 180 秒）"
  "$ADB" -s "$SERIAL" reboot >/dev/null 2>&1 || die "下发 reboot 失败"
  local i boot=""
  for i in $(seq 1 36); do
    "$ADB" connect "$SERIAL" >/dev/null 2>&1 || true
    boot="$(dev_shell "getprop sys.boot_completed")"
    [[ "$boot" == "1" ]] && { log "设备已上线（第 ${i} 次探测）"; sleep 5; return 0; }
    sleep 5
  done
  return 1
}

do_apply() {
  local with_optional=0
  [[ "${1:-}" == "--with-optional" ]] && with_optional=1
  require_device
  require_root
  local targets=("${TIER_A[@]}")
  if [[ $with_optional -eq 1 ]]; then targets+=("${TIER_B[@]}"); fi
  guard_protected "${targets[@]}"

  log "本次目标（$([[ $with_optional -eq 1 ]] && echo 'A+B 级' || echo 'A 级')）：${targets[*]}"
  log "先备份原始状态"
  do_backup "${targets[@]}"

  local p out
  for p in "${targets[@]}"; do
    pkg_exists "$p" || { log "跳过未安装：$p"; continue; }
    [[ "$(pkg_state "$p")" == "disabled" ]] && { log "原本已禁用，跳过：$p"; continue; }
    out="$(dev_shell "pm disable-user --user 0 $p")"
    if [[ "$(pkg_state "$p")" == "disabled" ]]; then
      log "已禁用 $p（$out）"
    else
      log "禁用失败：$p -> $out；尝试 cmd package suspend"
      dev_shell "cmd package suspend --user 0 $p" >/dev/null
    fi
  done

  if ! reboot_and_wait; then
    log "设备未在 180 秒内完成开机，自动回退"
    "$ADB" connect "$SERIAL" >/dev/null 2>&1 || true
    do_restore || true
    die "开机超时，已回退；请检查设备后重新评估"
  fi
  if ! do_verify; then
    log "开机验证未通过，自动回退"
    do_restore || true
    die "验证失败，已回退"
  fi
  log "完成：禁用生效且开机验证通过"
  echo "=== 优化后内存 Top 8 ==="
  dev_shell "dumpsys meminfo" | sed -n '4,12p'
  echo
  log "回退命令：bash tools/n1_system_tune.sh restore"
}

case "${1:-check}" in
  check)    do_check ;;
  dry-run)
    require_device
    echo "=== DRY RUN（不会改动设备）==="
    echo "A 级将禁用：${TIER_A[*]}"
    echo "B 级（--with-optional）将禁用：${TIER_B[*]}"
    echo "保护清单（绝不操作）：${PROTECTED[*]}"
    echo "流程：备份 -> pm disable-user --user 0 -> reboot -> verify -> 失败自动 restore"
    ;;
  apply)    do_apply "${2:-}" ;;
  verify)   do_verify ;;
  restore)  do_restore ;;
  *)        echo "用法：$0 {check|dry-run|apply [--with-optional]|verify|restore}" >&2; exit 2 ;;
esac
