#!/usr/bin/env bash
# 在国内机器（推荐：腾讯云服务器）上构建并发布前端，不经过 GitHub 托管 runner 跨境传包。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEPLOY_DIR="${DEPLOY_DIR:-/opt/Bot-Brief}"
IMAGE_REPOSITORY="${IMAGE_REPOSITORY:-bot-brief-frontend}"
NPM_REGISTRY="${NPM_REGISTRY:-https://registry.npmmirror.com}"
TARGET_SHA="${TARGET_SHA:-${GITHUB_SHA:-}}"
if [ -n "$TARGET_SHA" ]; then
  TARGET_SHA="$(printf '%s' "$TARGET_SHA" | tr -d '[:space:]' | tr '[:upper:]' '[:lower:]')"
  if ! [[ "$TARGET_SHA" =~ ^[0-9a-f]{12,40}$ ]]; then
    echo "ERROR: Invalid TARGET_SHA: '$TARGET_SHA'"
    exit 1
  fi
  short_sha="$(printf '%s' "$TARGET_SHA" | cut -c1-12)"
elif [ "${GITHUB_ACTIONS:-false}" = "true" ]; then
  echo "ERROR: TARGET_SHA or GITHUB_SHA is required in automated deployments."
  exit 1
elif git -C "$ROOT" rev-parse --short=12 HEAD >/dev/null 2>&1; then
  short_sha="$(git -C "$ROOT" rev-parse --short=12 HEAD)"
else
  echo "Cannot determine release SHA"
  exit 1
fi
image_tag="${IMAGE_REPOSITORY}:${short_sha}"

command -v docker >/dev/null 2>&1 || { echo "Docker is required"; exit 1; }
docker compose version >/dev/null
test -f "$ROOT/frontend/package.json"
mkdir -p "$DEPLOY_DIR"

if ! command -v npm >/dev/null 2>&1; then
  echo "Install Node.js 18+ on this machine first: https://npmmirror.com/mirrors/node"
  exit 1
fi

echo "Building frontend $image_tag"
free -m 2>/dev/null || true
df -h "$ROOT" 2>/dev/null || true
# 云主机内存不大，构建时给 Node 一个上限：真不够就干净地报错，
# 不要让整台机器进入 swap 后把 runner 一起拖到失联。
export NODE_OPTIONS="${NODE_OPTIONS:---max-old-space-size=1024}"
npm ci --prefix "$ROOT/frontend" --registry "$NPM_REGISTRY" \
  --no-audit --no-fund --prefer-offline --fetch-retries=2 --fetch-timeout=60000
npm run build --prefix "$ROOT/frontend"

stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage/dist"
cp -a "$ROOT/frontend/dist/." "$stage/dist/"
cp "$ROOT/frontend/nginx.conf" "$stage/default.conf"

base_image=""
# 必须优先使用纯净 nginx:alpine；本地没有时先尝试国内镜像拉取，绝不轻易基于上次产物无限叠层。
if docker image inspect nginx:alpine >/dev/null 2>&1; then
  base_image="nginx:alpine"
else
  for mirror in \
    docker.m.daocloud.io/library/nginx:alpine \
    m.daocloud.io/docker.io/library/nginx:alpine \
    docker.1ms.run/library/nginx:alpine \
    nginx:alpine; do
    echo "Pulling clean base image via $mirror"
    if docker pull "$mirror"; then
      [ "$mirror" = "nginx:alpine" ] || docker tag "$mirror" nginx:alpine
      base_image="nginx:alpine"
      break
    fi
  done
fi

if [ -z "$base_image" ]; then
  for candidate in bot-brief-frontend:local bot-brief-frontend:previous; do
    if docker image inspect "$candidate" >/dev/null 2>&1; then
      echo "WARNING: Falling back to $candidate; pull nginx:alpine soon to avoid layer bloat!"
      base_image="$candidate"
      break
    fi
  done
fi
if [ -z "$base_image" ]; then
  running_image="$(docker inspect --format '{{.Config.Image}}' bot-brief-frontend 2>/dev/null || true)"
  if [ -n "$running_image" ] && docker image inspect "$running_image" >/dev/null 2>&1; then
    echo "WARNING: Falling back to running image $running_image; pull nginx:alpine soon!"
    base_image="$running_image"
  fi
fi
if [ -z "$base_image" ]; then
  echo "No local nginx/frontend image. Pull once on the server, then retry:"
  echo "  docker pull docker.m.daocloud.io/library/nginx:alpine"
  echo "  docker tag docker.m.daocloud.io/library/nginx:alpine nginx:alpine"
  exit 1
fi
echo "Using frontend base image: $base_image"

printf '%s\n' \
  "FROM $base_image" \
  'COPY dist/ /usr/share/nginx/html/' \
  'COPY default.conf /etc/nginx/conf.d/default.conf' \
  > "$stage/Dockerfile"

previous_image="$(docker inspect --format '{{.Config.Image}}' bot-brief-frontend 2>/dev/null || true)"
docker build --no-cache -t "$image_tag" "$stage"
layer_count="$(docker inspect --format '{{len .RootFS.Layers}}' "$image_tag" 2>/dev/null || echo unknown)"
echo "Built $image_tag (layers=$layer_count)"

install -m 644 "$ROOT/docker-compose.yml" "$DEPLOY_DIR/docker-compose.yml"
cd "$DEPLOY_DIR"
FRONTEND_IMAGE="$image_tag" docker compose up -d --no-build --force-recreate --no-deps frontend

healthy=false
for _ in $(seq 1 20); do
  if curl -fsS --max-time 5 http://127.0.0.1:8080/ >/dev/null; then
    healthy=true
    break
  fi
  sleep 2
done

if [ "$healthy" = "true" ]; then
  expected_frontend_id="$(docker image inspect --format '{{.Id}}' "$image_tag")"
  frontend_running="$(docker inspect -f '{{.State.Running}}' bot-brief-frontend 2>/dev/null || true)"
  frontend_image_id="$(docker inspect -f '{{.Image}}' bot-brief-frontend 2>/dev/null || true)"
  if [ "$frontend_running" != "true" ] || [ "$frontend_image_id" != "$expected_frontend_id" ]; then
    echo "Frontend container running or image version check failed (running=$frontend_running)"
    healthy=false
  fi
fi

if [ "$healthy" != "true" ]; then
  echo "Frontend health check failed"
  docker logs --tail 200 bot-brief-frontend || true
  if [ -n "$previous_image" ] && docker image inspect "$previous_image" >/dev/null 2>&1; then
    FRONTEND_IMAGE="$previous_image" docker compose up -d --no-build --force-recreate --no-deps frontend
  fi
  docker image rm "$image_tag" >/dev/null 2>&1 || true
  exit 1
fi

if [ -n "$previous_image" ] && [ "$previous_image" != "$image_tag" ] && docker image inspect "$previous_image" >/dev/null 2>&1; then
  docker tag "$previous_image" bot-brief-frontend:previous
else
  docker image rm bot-brief-frontend:previous >/dev/null 2>&1 || true
fi
docker tag "$image_tag" bot-brief-frontend:local
current_id="$(docker image inspect --format '{{.Id}}' "$image_tag")"
previous_id="$(docker image inspect --format '{{.Id}}' bot-brief-frontend:previous 2>/dev/null || true)"
while IFS= read -r old_image; do
  [ -n "$old_image" ] || continue
  old_id="$(docker image inspect --format '{{.Id}}' "$old_image" 2>/dev/null || true)"
  if [ "$old_id" != "$current_id" ] && [ "$old_id" != "$previous_id" ]; then
    docker image rm "$old_image" >/dev/null 2>&1 || true
  fi
done < <(docker image ls bot-brief-frontend --format '{{.Repository}}:{{.Tag}}' | grep -E '^bot-brief-frontend:[0-9a-f]{12,}$' || true)
docker image prune -f >/dev/null 2>&1 || true
docker builder prune --filter 'until=168h' -f >/dev/null 2>&1 || true
echo "Frontend deployed: $image_tag"
