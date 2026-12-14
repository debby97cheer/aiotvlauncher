#!/usr/bin/env bash
# 一键出包：编译 -> 按统一命名复制到 dist/ -> 清理旧版本 -> 打印校验和
#
# 用法：
#   tools/package.sh            # 按 tools/versioning.py 的进位规则递增版本号，再编译 release 并同步到 dist/
#   SKIP_BUILD=1 tools/package.sh   # 只做同步与清理（产物已存在时，不动版本号）
#   NO_BUMP=1 tools/package.sh      # 本次不递增版本号（补包/重打包用）
#
# 命名规则唯一来源是 app/build.gradle.kts 里的 `appVersionName` +
# `androidComponents.onVariants`：产物固定为
#   aiotvlauncher_v<版本>_arm64-v8a.apk
#   aiotvlauncher_v<版本>_armeabi-v7a.apk
#   aiotvlauncher_v<版本>_universal.apk
# 本脚本不重新命名，只负责搬运与清理，避免出现「Gradle 一套、脚本一套」。
set -euo pipefail

cd "$(dirname "$0")/.."
PROJECT_DIR="$(pwd)"
PARENT_DIR="$(cd .. && pwd)"
TOOLS_DIR="$PARENT_DIR/tools"

# 必须用 JDK 17（AGP 8.12 要求），而系统环境里的 JAVA_HOME 常常是 11 —— 盲信它
# 会直接报「Android Gradle plugin requires Java 17 to run. You are currently using Java 11」。
# 所以：工程自带的 JDK 存在就优先用它，只在找不到时才回落到外部 JAVA_HOME。
if command -v cygpath >/dev/null 2>&1; then
  PROJECT_JDK="$(cygpath -m "$TOOLS_DIR")/jdk-17.0.20.1+1"
else
  PROJECT_JDK="$TOOLS_DIR/jdk-17.0.20.1+1"
fi
if [[ -x "$PROJECT_JDK/bin/java.exe" || -x "$PROJECT_JDK/bin/java" ]]; then
  export JAVA_HOME="$PROJECT_JDK"
fi
GRADLE="$TOOLS_DIR/gradle-8.14.3/bin/gradle"
DIST="$PROJECT_DIR/dist"

if [[ ! -x "$GRADLE" ]]; then
  echo "找不到 Gradle：$GRADLE" >&2
  exit 1
fi

# 版本号从构建文件里读，保证和 APK 文件名、versionName 是同源
VERSION="$(grep -oE '^val appVersionName = "[^"]+"' app/build.gradle.kts | head -1 | sed -E 's/.*"(.*)"/\1/')"
if [[ -z "${VERSION:-}" ]]; then
  echo "无法从 app/build.gradle.kts 读出 appVersionName" >&2
  exit 1
fi
# ── 版本号自动递增（进位规则唯一来源：tools/versioning.py）────────────
# 规则：三段 MAJOR.MINOR.PATCH，单段 0-9；满 9 进位，不会出现 v5.8.10。
#   5.8.5 -> 5.8.6 -> ... -> 5.8.9 -> 5.9.0 -> ... -> 5.9.9 -> 6.0.0
#   versionCode 始终 +1，不受进位影响；
#   v 前缀由 Gradle 的 aiotvlauncher_v${appVersionName}_${abi}.apk 提供。
# 为什么放在编译之前、而不是放在 Gradle 任务里：
#   versionName 在**配置阶段**就被读进 APK 文件名了，若在构建过程中改文件，
#   这一次产出的仍是旧名字，会出现「文件名比实际版本慢一拍」的错位。
# SKIP_BUILD=1（只同步）与 NO_BUMP=1（刻意不升）都不递增。
# 编译失败时用 versioning.py prev 精确回滚（进位后不能再「最后一段 -1」，
# 否则 5.8.0 会算出 5.8.-1 这种非法版本并把构建文件写坏）。
BUMPED=0
PREV_NAME=""
PREV_CODE=""
if [[ "${SKIP_BUILD:-0}" != "1" && "${NO_BUMP:-0}" != "1" ]]; then
  if ! python "$PROJECT_DIR/tools/versioning.py" bump app/build.gradle.kts; then
    echo "版本号递增失败，已中止（未编译）" >&2
    exit 1
  fi
  VERSION="$(grep -oE '^val appVersionName = "[^"]+"' app/build.gradle.kts | head -1 | sed -E 's/.*"(.*)"/\1/')"
  PREV_NAME="$(python "$PROJECT_DIR/tools/versioning.py" prev "$VERSION")"
  PREV_CODE="$(grep -oE '^val appVersionCode = [0-9]+' app/build.gradle.kts | head -1 | grep -oE '[0-9]+$')"
  PREV_CODE=$((PREV_CODE - 1))
  BUMPED=1
  echo "== 版本号已递增，本次目标 v$VERSION（上一版 v$PREV_NAME）=="
else
  echo "== 目标版本 v$VERSION（本次不递增） =="
fi

if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  echo "== 编译 :app:packageDist =="
  set +e
  "$GRADLE" :app:packageDist --console=plain
  GRADLE_RC=$?
  set -e
  if [[ $GRADLE_RC -ne 0 ]]; then
    if [[ "$BUMPED" == "1" ]]; then
      python - "$PREV_NAME" "$PREV_CODE" <<'PYEOF'
import re, sys
name, code = sys.argv[1], sys.argv[2]
p = 'app/build.gradle.kts'
s = open(p, encoding='utf-8').read()
s = re.sub(r'(val appVersionName = ")[^"]+(")', r'\g<1>' + name + r'\g<2>', s, count=1)
s = re.sub(r'(val appVersionCode = )\d+', r'\g<1>' + code, s, count=1)
open(p, 'w', encoding='utf-8', newline='').write(s)
PYEOF
      echo "编译失败：版本号已回滚到 v$PREV_NAME / $PREV_CODE（不占用新版本号）" >&2
    else
      echo "编译失败（NO_BUMP=1，未改动版本号）" >&2
    fi
    exit $GRADLE_RC
  fi
else
  echo "== 跳过编译（SKIP_BUILD=1） =="
  mkdir -p "$DIST"
  cp -f "$PROJECT_DIR"/app/build/outputs/apk/release/aiotvlauncher_v"$VERSION"_*.apk "$DIST"/ 2>/dev/null || true
fi

# 清理 dist 里其它版本的 APK（只认 aiotvlauncher_v*.apk，不碰 handover / 源码快照）
shopt -s nullglob
for f in "$DIST"/aiotvlauncher_v*.apk; do
  base="$(basename "$f")"
  if [[ "$base" != aiotvlauncher_v"$VERSION"_* ]]; then
    rm -f "$f"
    echo "  已删除旧版本：$base"
  fi
done
shopt -u nullglob

echo
echo "== dist 产物 =="
( cd "$DIST" && ls -l --time-style=+%H:%M aiotvlauncher_v"$VERSION"_*.apk 2>/dev/null | awk '{printf "  %-42s %8.2f MiB\n", $NF, $5/1048576}' )
echo
echo "== sha256 =="
( cd "$DIST" && sha256sum aiotvlauncher_v"$VERSION"_*.apk 2>/dev/null | sed 's/^/  /' )
echo
echo "完成：$DIST"
