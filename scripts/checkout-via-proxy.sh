#!/usr/bin/env bash
# 从国内机器下载 GitHub 源码包。代理对 git 协议经常 404，所以走精确 SHA archive。
set -euo pipefail

test -n "${GITHUB_WORKSPACE:-}" || { echo "GITHUB_WORKSPACE is required"; exit 1; }
test -n "${GITHUB_REPOSITORY:-}" || { echo "GITHUB_REPOSITORY is required"; exit 1; }
TARGET_SHA="${TARGET_SHA:-${GITHUB_SHA:-}}"
TARGET_SHA="$(printf '%s' "$TARGET_SHA" | tr -d '[:space:]' | tr '[:upper:]' '[:lower:]')"
if ! [[ "$TARGET_SHA" =~ ^[0-9a-f]{40}$ ]]; then
  echo "ERROR: Valid 40-char TARGET_SHA or GITHUB_SHA is required (got '$TARGET_SHA')"
  exit 1
fi

mkdir -p "$GITHUB_WORKSPACE"
cd "$GITHUB_WORKSPACE"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# 只按精确 commit SHA 拉取，不回退到 refs/heads/main，避免测试与部署代码错位。
candidates=(
  "https://ghfast.top/https://github.com/${GITHUB_REPOSITORY}/archive/${TARGET_SHA}.tar.gz"
  "https://gh-proxy.com/https://github.com/${GITHUB_REPOSITORY}/archive/${TARGET_SHA}.tar.gz"
  "https://gh-proxy.com/https://codeload.github.com/${GITHUB_REPOSITORY}/tar.gz/${TARGET_SHA}"
  "https://ui.ghproxy.cc/https://github.com/${GITHUB_REPOSITORY}/archive/${TARGET_SHA}.tar.gz"
  "https://github.com/${GITHUB_REPOSITORY}/archive/${TARGET_SHA}.tar.gz"
)

archive="$tmp/src.tar.gz"
downloaded=false
# 先用较短超时快速轮询，避免在单个卡死代理上白等 3 分钟；若首轮全失败再放宽超时重试一次。
for pass in 1 2; do
  if [ "$pass" = "1" ]; then
    connect_timeout=8
    max_time=45
  else
    connect_timeout=15
    max_time=120
  fi
  for url in "${candidates[@]}"; do
    echo "Downloading source archive (pass ${pass}): ${url}"
    if curl -fsSL --connect-timeout "$connect_timeout" --max-time "$max_time" -o "$archive" "$url"; then
      if tar -tzf "$archive" >/dev/null 2>&1; then
        downloaded=true
        break 2
      fi
    fi
    rm -f "$archive"
  done
done

if [ "$downloaded" != "true" ]; then
  echo "Could not download the repository archive for ${TARGET_SHA}"
  exit 1
fi

tar -xzf "$archive" -C "$tmp"
extracted="$(find "$tmp" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
test -n "$extracted"
find "$GITHUB_WORKSPACE" -mindepth 1 -maxdepth 1 -exec rm -rf {} +
cp -a "$extracted"/. "$GITHUB_WORKSPACE/"
test -f docker-compose.yml
test -f scripts/deploy_plan.py
test -d frontend
test -d backend
