#!/usr/bin/env bash
set -euo pipefail

# Sync NextTV bundled Open Shelf catalog & inspect upstream Kotlin changes.
# Usage:
#   bash tools/sync_openshelf.sh           # copy updated catalog.json, report code diff, update lockfile
#   bash tools/sync_openshelf.sh --check   # inspect only, do not modify files

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOCK_FILE="$ROOT/tools/openshelf_upstream.lock"
ASSET_DST="$ROOT/app/src/main/assets/openshelf_catalog.json"

CHECK_ONLY=0
if [[ "${1:-}" == "--check" ]]; then
  CHECK_ONLY=1
fi

if [[ ! -f "$LOCK_FILE" ]]; then
  echo "Missing lockfile: $LOCK_FILE" >&2
  exit 1
fi

# Read lockfile safely
REPO=""
BRANCH="main"
OLD_COMMIT=""
OLD_VERSION=""
OLD_GENERATED=""
while IFS='=' read -r k v; do
  case "$k" in
    repo) REPO="${v//$'\r'/}" ;;
    branch) BRANCH="${v//$'\r'/}" ;;
    commit) OLD_COMMIT="${v//$'\r'/}" ;;
    version) OLD_VERSION="${v//$'\r'/}" ;;
    catalog_generated) OLD_GENERATED="${v//$'\r'/}" ;;
  esac
done < "$LOCK_FILE"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

echo "[openshelf] Cloning $REPO ($BRANCH)..."
if ! git clone --branch "$BRANCH" --depth 80 "$REPO" "$TMP_DIR/repo" 2>/dev/null; then
  echo "[openshelf] Direct clone failed, trying gh-proxy.com mirror..."
  git clone --branch "$BRANCH" --depth 80 "https://gh-proxy.com/$REPO" "$TMP_DIR/repo"
fi

UP_REPO="$TMP_DIR/repo"
NEW_COMMIT="$(git -C "$UP_REPO" rev-parse HEAD)"
NEW_VERSION="$(grep -oE 'versionName *= *"[^"]+"' "$UP_REPO/app/build.gradle.kts" | head -n1 | sed -E 's/.*"([^"]+)".*/\1/' || true)"
UP_CATALOG="$UP_REPO/app/src/main/assets/catalog.json"
NEW_GENERATED=""
if [[ -f "$UP_CATALOG" ]]; then
  NEW_GENERATED="$(head -c 256 "$UP_CATALOG" | grep -oE '"generated"[[:space:]]*:[[:space:]]*"[^"]+"' | head -n1 | sed -E 's/.*"([^"]+)".*/\1/' || true)"
fi

echo "------------------------------------------------------------"
echo "Locked commit   : $OLD_COMMIT (version=$OLD_VERSION, catalog=$OLD_GENERATED)"
echo "Upstream commit : $NEW_COMMIT (version=${NEW_VERSION:-unknown}, catalog=${NEW_GENERATED:-unknown})"
echo "------------------------------------------------------------"

if [[ -n "$OLD_COMMIT" && "$OLD_COMMIT" != "$NEW_COMMIT" ]]; then
  if git -C "$UP_REPO" cat-file -e "${OLD_COMMIT}^{commit}" 2>/dev/null; then
    echo "[openshelf] Upstream Kotlin/manifest changes since $OLD_COMMIT:"
    git -C "$UP_REPO" log --oneline "${OLD_COMMIT}..HEAD" -- app/src/main/java app/src/main/AndroidManifest.xml app/src/main/res/values-zh-rCN || true
    echo ""
    git -C "$UP_REPO" diff --stat "${OLD_COMMIT}..HEAD" -- app/src/main/java app/src/main/AndroidManifest.xml app/src/main/res/values-zh-rCN || true
  else
    echo "[openshelf] Old commit $OLD_COMMIT not within shallow depth 80; showing recent 15 commits:"
    git -C "$UP_REPO" log --oneline -n 15 -- app/src/main/java app/src/main/AndroidManifest.xml || true
  fi
else
  echo "[openshelf] Commit unchanged."
fi

if [[ "$CHECK_ONLY" -eq 1 ]]; then
  echo "[openshelf] --check mode: no files modified."
  exit 0
fi

if [[ -f "$UP_CATALOG" ]]; then
  cp "$UP_CATALOG" "$ASSET_DST"
  echo "[openshelf] Updated $ASSET_DST"
else
  echo "[openshelf] Warning: upstream catalog not found at $UP_CATALOG" >&2
fi

cat > "$LOCK_FILE" <<EOF
repo=$REPO
branch=$BRANCH
commit=$NEW_COMMIT
version=${NEW_VERSION:-$OLD_VERSION}
catalog_generated=${NEW_GENERATED:-$OLD_GENERATED}
EOF
echo "[openshelf] Updated $LOCK_FILE"
