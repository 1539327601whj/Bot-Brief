#!/usr/bin/env bash
# 在国内机器上构建并发布后端 / automation，不经过 GitHub 托管 runner 跨境传包。
# 环境变量沿用服务器上已有的 /opt/Bot-Brief/.env.deploy，不从 GitHub Secrets 覆盖。
# 支持 DEPLOY_SCOPE=all|backend|automation（默认 all），实现 Java 后端与 Python 自动化按需独立发布。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEPLOY_DIR="${DEPLOY_DIR:-/opt/Bot-Brief}"
IMAGE_REPOSITORY="${IMAGE_REPOSITORY:-bot-brief-backend}"
POLLER_REPOSITORY="${POLLER_REPOSITORY:-bot-brief-poller}"
if [ "${GITHUB_ACTIONS:-false}" = "true" ] || [ "${REQUIRE_EXPLICIT_SCOPE:-false}" = "true" ]; then
  if [ -z "${DEPLOY_SCOPE:-}" ]; then
    echo "ERROR: DEPLOY_SCOPE must be explicitly set (all, backend, or automation) in automated deployments."
    exit 1
  fi
elif [ -n "${DEPLOY_SCOPE+x}" ] && [ -z "$DEPLOY_SCOPE" ]; then
  echo "ERROR: DEPLOY_SCOPE must not be empty (expected all, backend, or automation)."
  exit 1
else
  DEPLOY_SCOPE="${DEPLOY_SCOPE:-all}"
fi
ENV_FILE="$DEPLOY_DIR/.env.deploy"
COMPOSE_ENV_FILE="$ENV_FILE"
readable_env_copy=""

cleanup() {
  if [ -n "$readable_env_copy" ]; then
    rm -f "$readable_env_copy"
  fi
}
trap cleanup EXIT

case "$DEPLOY_SCOPE" in
  all)
    deploy_backend=true
    deploy_automation=true
    ;;
  backend)
    deploy_backend=true
    deploy_automation=false
    ;;
  automation)
    deploy_backend=false
    deploy_automation=true
    ;;
  *)
    echo "Unsupported DEPLOY_SCOPE: $DEPLOY_SCOPE (expected all, backend, or automation)"
    exit 1
    ;;
esac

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
poller_tag="${POLLER_REPOSITORY}:${short_sha}"

command -v docker >/dev/null 2>&1 || { echo "Docker is required"; exit 1; }
docker compose version >/dev/null
test -f "$ROOT/backend/Dockerfile"
test -f "$ROOT/automation/Dockerfile"
test -f "$ROOT/docker-compose.yml"
mkdir -p "$DEPLOY_DIR"

prepare_env_file() {
  if [ ! -e "$ENV_FILE" ]; then
    echo "Missing $ENV_FILE. Keep the existing production env file on the server."
    exit 1
  fi
  if [ -r "$ENV_FILE" ]; then
    return 0
  fi

  echo "Cannot read $ENV_FILE as $(id -un)."
  ls -l "$ENV_FILE" 2>/dev/null || sudo -n ls -l "$ENV_FILE" 2>/dev/null || true

  if sudo -n cat "$ENV_FILE" >/dev/null 2>&1; then
    readable_env_copy="$(mktemp)"
    sudo -n cat "$ENV_FILE" > "$readable_env_copy"
    chmod 600 "$readable_env_copy"
    ENV_FILE="$readable_env_copy"
    COMPOSE_ENV_FILE="$readable_env_copy"
    echo "Using a temporary readable copy of the deploy env file."
    return 0
  fi

  echo "Grant the GitHub Actions runner read access, then rerun deploy:"
  echo "  sudo chmod 640 $DEPLOY_DIR/.env.deploy"
  echo "  sudo chgrp $(id -gn) $DEPLOY_DIR/.env.deploy"
  exit 1
}

env_value() {
  awk -F= -v key="$1" '$1 == key {sub(/^[^=]*=/, ""); gsub(/\r/, ""); print; exit}' "$ENV_FILE"
}

require_env() {
  local key="$1"
  local value
  value="$(env_value "$key")"
  if [ -z "$value" ]; then
    echo "Missing or empty $key in deploy env file"
    exit 1
  fi
  printf '%s' "$value"
}

prepare_env_file

ensure_image() {
  local name="$1"
  shift
  if docker image inspect "$name" >/dev/null 2>&1; then
    echo "Using local image $name"
    return 0
  fi
  local src
  for src in "$@"; do
    echo "Pulling $src"
    if docker pull "$src"; then
      docker tag "$src" "$name"
      return 0
    fi
  done
  echo "Missing image $name. Pull it on the server via a China mirror and retag as $name."
  return 1
}

ensure_image mysql:8.0 \
  docker.m.daocloud.io/library/mysql:8.0 \
  m.daocloud.io/docker.io/library/mysql:8.0 \
  mysql:8.0

if [ "$deploy_backend" = "true" ]; then
  ensure_image eclipse-temurin:17-jre \
    docker.m.daocloud.io/library/eclipse-temurin:17-jre \
    m.daocloud.io/docker.io/library/eclipse-temurin:17-jre \
    eclipse-temurin:17-jre
  ensure_image maven:3.9-eclipse-temurin-17 \
    docker.m.daocloud.io/library/maven:3.9-eclipse-temurin-17 \
    m.daocloud.io/docker.io/library/maven:3.9-eclipse-temurin-17 \
    maven:3.9-eclipse-temurin-17
fi

if [ "$deploy_automation" = "true" ]; then
  ensure_image python:3.11-slim \
    docker.m.daocloud.io/library/python:3.11-slim \
    m.daocloud.io/docker.io/library/python:3.11-slim \
    python:3.11-slim
fi

db_host="$(require_env DB_HOST)"
db_port="$(require_env DB_PORT)"
db_user="$(require_env DB_USER)"
db_name="$(require_env DB_NAME)"
db_password="$(require_env DB_PASSWORD)"

run_mysql_query() {
  local sql="$1"
  docker run --rm --pull=never \
    --add-host=host.docker.internal:host-gateway \
    -e MYSQL_PWD="$db_password" \
    mysql:8.0 \
    mysql -N -s --connect-timeout=10 \
    -h "$db_host" \
    -P "$db_port" \
    -u "$db_user" \
    "$db_name" \
    -e "$sql"
}

if [ "$deploy_backend" = "true" ]; then
  echo "Building backend $image_tag"
  docker build -t "$image_tag" "$ROOT/backend"
fi

if [ "$deploy_automation" = "true" ]; then
  echo "Building automation (poller/warehouse) $poller_tag"
  docker build -t "$poller_tag" "$ROOT/automation"
fi

schema_ready="$(
  run_mysql_query "SELECT COUNT(*) = 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'topic_sections' UNION ALL SELECT COUNT(*) = 1 FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'reports' AND column_name = 'user_id' UNION ALL SELECT COUNT(*) = 1 FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'reports' AND column_name = 'display_time' UNION ALL SELECT COUNT(*) = 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'ops_heartbeat' UNION ALL SELECT COUNT(*) = 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'topic_generation_status' UNION ALL SELECT COUNT(*) = 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'screener_universe_snapshot' UNION ALL SELECT COUNT(*) = 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'screener_universe_stock';"
)"
if [ "$(printf '%s\n' "$schema_ready" | tr -d '\r' | sort -u)" != "1" ]; then
  [ "$deploy_backend" = "true" ] && docker image rm "$image_tag" >/dev/null 2>&1 || true
  [ "$deploy_automation" = "true" ] && docker image rm "$poller_tag" >/dev/null 2>&1 || true
  echo "Database schema is missing required tables/columns (V10-V13). Back up the database and apply missing migrations."
  exit 1
fi

previous_backend="$(docker inspect --format '{{.Config.Image}}' bot-brief-backend 2>/dev/null || true)"
previous_poller="$(docker inspect --format '{{.Config.Image}}' bot-brief-poller 2>/dev/null || true)"
previous_warehouse="$(docker inspect --format '{{.Config.Image}}' bot-brief-warehouse 2>/dev/null || true)"
had_previous_compose=false
if [ -f "$DEPLOY_DIR/docker-compose.yml" ]; then
  cp -p "$DEPLOY_DIR/docker-compose.yml" "$DEPLOY_DIR/docker-compose.yml.previous"
  had_previous_compose=true
fi
install -m 644 "$ROOT/docker-compose.yml" "$DEPLOY_DIR/docker-compose.yml"

include_warehouse=false
if [ "$deploy_automation" = "true" ]; then
  # 通过容器内 mysql:8.0 客户端检查，避免宿主机无法解析 host.docker.internal 而静默跳过 warehouse 更新。
  warehouse_schema_ready="$(
    run_mysql_query "SELECT COUNT(*) = 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'md_sync_job';"
  )"
  if [ "$(printf '%s' "$warehouse_schema_ready" | tr -d '\r\n')" = "1" ]; then
    include_warehouse=true
  else
    echo "Warning: md_sync_job table not found; skipping warehouse container deployment."
  fi
fi

compose_services=""
if [ "$deploy_backend" = "true" ]; then
  compose_services="backend"
fi
if [ "$deploy_automation" = "true" ]; then
  compose_services="${compose_services:+$compose_services }poller"
  if [ "$include_warehouse" = "true" ]; then
    compose_services="$compose_services warehouse"
  fi
fi

effective_backend_image="${previous_backend:-bot-brief-backend:local}"
effective_poller_image="${previous_poller:-bot-brief-poller:local}"
[ "$deploy_backend" = "true" ] && effective_backend_image="$image_tag"
[ "$deploy_automation" = "true" ] && effective_poller_image="$poller_tag"

echo "Deploying services (scope=$DEPLOY_SCOPE): $compose_services"
cd "$DEPLOY_DIR"
BACKEND_IMAGE="$effective_backend_image" POLLER_IMAGE="$effective_poller_image" \
  docker compose --env-file "$COMPOSE_ENV_FILE" up -d --no-build --force-recreate --no-deps $compose_services

healthy=true

if [ "$deploy_backend" = "true" ]; then
  backend_ok=false
  require_push_enc="false"
  if [ -n "$(env_value PUSH_CHANNEL_ENCRYPTION_KEY)" ]; then
    require_push_enc="true"
  fi
  for _ in $(seq 1 30); do
    if python3 "$ROOT/scripts/deploy_plan.py" check-health \
      --url "http://127.0.0.1:8081/api/health" \
      --deploy-scope "$DEPLOY_SCOPE" \
      --require-push-encryption "$require_push_enc" \
      --timeout 5; then
      backend_ok=true
      break
    fi
    sleep 2
  done
  if [ "$backend_ok" != "true" ]; then
    echo "Backend critical health check failed"
    healthy=false
  else
    expected_backend_id="$(docker image inspect --format '{{.Id}}' "$image_tag")"
    backend_running="$(docker inspect -f '{{.State.Running}}' bot-brief-backend 2>/dev/null || true)"
    backend_image_id="$(docker inspect -f '{{.Image}}' bot-brief-backend 2>/dev/null || true)"
    if [ "$backend_running" != "true" ] || [ "$backend_image_id" != "$expected_backend_id" ]; then
      echo "Backend container running or image version check failed (running=$backend_running)"
      healthy=false
    fi
  fi
fi

if [ "$deploy_automation" = "true" ]; then
  sleep 3
  expected_poller_id="$(docker image inspect --format '{{.Id}}' "$poller_tag")"
  poller_running="$(docker inspect -f '{{.State.Running}}' bot-brief-poller 2>/dev/null || true)"
  poller_image_id="$(docker inspect -f '{{.Image}}' bot-brief-poller 2>/dev/null || true)"
  if [ "$poller_running" != "true" ] || [ "$poller_image_id" != "$expected_poller_id" ]; then
    echo "Poller container health or image version check failed (running=$poller_running)"
    healthy=false
  elif docker logs --since 15s bot-brief-poller 2>&1 | grep -Eq "ModuleNotFoundError|ImportError|SyntaxError|IndentationError"; then
    echo "Poller startup log contains fatal Python import/syntax error"
    healthy=false
  fi

  if [ "$include_warehouse" = "true" ]; then
    warehouse_running="$(docker inspect -f '{{.State.Running}}' bot-brief-warehouse 2>/dev/null || true)"
    warehouse_image_id="$(docker inspect -f '{{.Image}}' bot-brief-warehouse 2>/dev/null || true)"
    if [ "$warehouse_running" != "true" ] || [ "$warehouse_image_id" != "$expected_poller_id" ]; then
      echo "Warehouse container health or image version check failed (running=$warehouse_running)"
      healthy=false
    elif ! docker exec bot-brief-warehouse python scripts/verify_warehouse_schema.py --manifest --json --connect-timeout 5 >/dev/null; then
      echo "Warehouse schema verification failed inside updated container"
      healthy=false
    fi
  fi
fi

if [ "$healthy" != "true" ]; then
  echo "Deployment verification failed; rolling back..."
  [ "$deploy_backend" = "true" ] && (docker logs --tail 200 bot-brief-backend || true)
  [ "$deploy_automation" = "true" ] && (docker logs --tail 200 bot-brief-poller || true)
  [ "$include_warehouse" = "true" ] && (docker logs --tail 200 bot-brief-warehouse || true)

  if [ "$had_previous_compose" = "true" ]; then
    install -m 644 "$DEPLOY_DIR/docker-compose.yml.previous" "$DEPLOY_DIR/docker-compose.yml"
  fi

  if [ "$deploy_backend" = "true" ] && [ -n "$previous_backend" ] && docker image inspect "$previous_backend" >/dev/null 2>&1; then
    echo "Rolling back backend to $previous_backend"
    BACKEND_IMAGE="$previous_backend" POLLER_IMAGE="$effective_poller_image" \
      docker compose --env-file "$COMPOSE_ENV_FILE" up -d --no-build --force-recreate --no-deps backend || true
  fi
  if [ "$deploy_automation" = "true" ] && [ -n "$previous_poller" ] && docker image inspect "$previous_poller" >/dev/null 2>&1; then
    echo "Rolling back poller to $previous_poller"
    BACKEND_IMAGE="$effective_backend_image" POLLER_IMAGE="$previous_poller" \
      docker compose --env-file "$COMPOSE_ENV_FILE" up -d --no-build --force-recreate --no-deps poller || true
  fi
  if [ "$include_warehouse" = "true" ] && [ -n "$previous_warehouse" ] && docker image inspect "$previous_warehouse" >/dev/null 2>&1; then
    echo "Rolling back warehouse to $previous_warehouse"
    BACKEND_IMAGE="$effective_backend_image" POLLER_IMAGE="$previous_warehouse" \
      docker compose --env-file "$COMPOSE_ENV_FILE" up -d --no-build --force-recreate --no-deps warehouse || true
  fi

  [ "$deploy_backend" = "true" ] && docker image rm "$image_tag" >/dev/null 2>&1 || true
  [ "$deploy_automation" = "true" ] && docker image rm "$poller_tag" >/dev/null 2>&1 || true
  rm -f "$DEPLOY_DIR/docker-compose.yml.previous"
  exit 1
fi
rm -f "$DEPLOY_DIR/docker-compose.yml.previous"

if [ "$deploy_backend" = "true" ]; then
  if [ -n "$previous_backend" ] && [ "$previous_backend" != "$image_tag" ] && docker image inspect "$previous_backend" >/dev/null 2>&1; then
    docker tag "$previous_backend" bot-brief-backend:previous
  else
    docker image rm bot-brief-backend:previous >/dev/null 2>&1 || true
  fi
  docker tag "$image_tag" bot-brief-backend:local
  current_id="$(docker image inspect --format '{{.Id}}' "$image_tag")"
  previous_id="$(docker image inspect --format '{{.Id}}' bot-brief-backend:previous 2>/dev/null || true)"
  while IFS= read -r old_image; do
    [ -n "$old_image" ] || continue
    old_id="$(docker image inspect --format '{{.Id}}' "$old_image" 2>/dev/null || true)"
    if [ "$old_id" != "$current_id" ] && [ "$old_id" != "$previous_id" ]; then
      docker image rm "$old_image" >/dev/null 2>&1 || true
    fi
  done < <(docker image ls bot-brief-backend --format '{{.Repository}}:{{.Tag}}' | grep -E '^bot-brief-backend:[0-9a-f]{12,}$' || true)
  echo "Backend deployed: $image_tag"
fi

if [ "$deploy_automation" = "true" ]; then
  if [ -n "$previous_poller" ] && [ "$previous_poller" != "$poller_tag" ] && docker image inspect "$previous_poller" >/dev/null 2>&1; then
    docker tag "$previous_poller" bot-brief-poller:previous
  else
    docker image rm bot-brief-poller:previous >/dev/null 2>&1 || true
  fi
  docker tag "$poller_tag" bot-brief-poller:local
  poller_current_id="$(docker image inspect --format '{{.Id}}' "$poller_tag")"
  poller_previous_id="$(docker image inspect --format '{{.Id}}' bot-brief-poller:previous 2>/dev/null || true)"
  while IFS= read -r old_image; do
    [ -n "$old_image" ] || continue
    old_id="$(docker image inspect --format '{{.Id}}' "$old_image" 2>/dev/null || true)"
    if [ "$old_id" != "$poller_current_id" ] && [ "$old_id" != "$poller_previous_id" ]; then
      docker image rm "$old_image" >/dev/null 2>&1 || true
    fi
  done < <(docker image ls bot-brief-poller --format '{{.Repository}}:{{.Tag}}' | grep -E '^bot-brief-poller:[0-9a-f]{12,}$' || true)
  echo "Poller deployed: $poller_tag"
  if [ "$include_warehouse" = "true" ]; then
    echo "Warehouse deployed: $poller_tag"
  fi
fi

docker image prune -f >/dev/null 2>&1 || true
# 清理 7 天前历史 BuildKit 缓存，保留近期 Maven/pip 缓存，防止磁盘再次无限膨胀。
docker builder prune --filter 'until=168h' -f >/dev/null 2>&1 || true
