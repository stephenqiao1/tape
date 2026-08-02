#!/usr/bin/env bash
#
# Bring up the whole stack in Docker Compose: database, ingested session, engine, viewer.
#
# The images copy pre-built artifacts rather than building inside Docker (see the Dockerfiles for
# why), so this script is the missing half: it builds the jar and the bundle, then hands them to
# compose. Running `docker compose --profile stack up` without it will build an image from
# whatever artifacts happen to be lying around, or fail because there are none.
#
# Usage:
#   scripts/stack.sh up          build artifacts, build images, start, wait until ready
#   scripts/stack.sh up --skip-build   start with the artifacts already on disk
#   scripts/stack.sh down        stop and remove containers, keep the ingested data
#   scripts/stack.sh clean       stop and remove containers *and* the database volume
#   scripts/stack.sh logs        follow the engine's logs

set -Eeuo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE=(docker compose -f "${REPO_ROOT}/infra/docker-compose.yml" --profile stack)

ENGINE_PORT="${ENGINE_PORT:-8080}"
WEB_PORT="${WEB_PORT:-5173}"
SYMBOL="${TAPE_SYMBOL:-AAPL}"
SESSION_DATE="${TAPE_DATE:-2012-06-21}"

# Ingest is four hundred thousand rows through COPY plus a full detector pass. Two minutes is
# generous on a laptop and not generous on a cold CI runner, which is why it is a variable.
READY_TIMEOUT_SECONDS="${READY_TIMEOUT_SECONDS:-240}"

log() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }

require_data() {
  local dir="${REPO_ROOT}/data/raw/nasdaq/${SYMBOL}/${SESSION_DATE}"
  if ! compgen -G "${dir}/*_message_10.csv" > /dev/null; then
    cat >&2 <<EOF
No session data at ${dir}.

The stack ingests a real LOBSTER session; it does not ship with one, because a bulk capture is not
a golden file (AGENTS.md §2) and data/ is gitignored. Fetch it first:

    scripts/fetch-data.sh

That script verifies the CSVs against pinned SHA-256 digests, so what you get is the session every
golden expectation in this repository was derived from.
EOF
    exit 1
  fi
}

build_artifacts() {
  log "building the engine jar"
  (cd "${REPO_ROOT}/services/engine" && ./gradlew --quiet bootJar)

  log "building the viewer bundle"
  (cd "${REPO_ROOT}" && pnpm --filter @tape/web build)
}

wait_for_ready() {
  local deadline=$((SECONDS + READY_TIMEOUT_SECONDS))
  log "waiting for the engine on :${ENGINE_PORT} (ingest runs first, so this takes a minute)"
  until curl -fsS "http://localhost:${ENGINE_PORT}/actuator/health/readiness" > /dev/null 2>&1; do
    if ((SECONDS > deadline)); then
      echo "engine did not become ready within ${READY_TIMEOUT_SECONDS}s" >&2
      "${COMPOSE[@]}" ps
      "${COMPOSE[@]}" logs --tail 60 loader engine >&2
      exit 1
    fi
    sleep 2
  done

  log "waiting for the viewer on :${WEB_PORT}"
  until curl -fsS "http://localhost:${WEB_PORT}/" > /dev/null 2>&1; do
    if ((SECONDS > deadline)); then
      echo "viewer did not become ready within ${READY_TIMEOUT_SECONDS}s" >&2
      exit 1
    fi
    sleep 1
  done
}

report() {
  local alerts
  # Counted properly rather than by counting braces: an alert carries a nested evidence object, so
  # a brace count reports roughly twice the truth.
  alerts="$(curl -fsS "http://localhost:${ENGINE_PORT}/api/alerts/${SYMBOL}/${SESSION_DATE}" |
    node -e 'let b="";process.stdin.on("data",c=>{b+=c}).on("end",()=>{console.log(JSON.parse(b).length)})')"
  cat <<EOF

  viewer   http://localhost:${WEB_PORT}/
  engine   http://localhost:${ENGINE_PORT}/
  metrics  http://localhost:${ENGINE_PORT}/actuator/prometheus
  session  ${SYMBOL}@${SESSION_DATE}, ${alerts} alerts

EOF
}

case "${1:-up}" in
  up)
    require_data
    if [[ "${2:-}" != "--skip-build" ]]; then
      build_artifacts
    fi
    log "building images and starting"
    "${COMPOSE[@]}" up -d --build --wait-timeout "${READY_TIMEOUT_SECONDS}" timescale
    # The loader is a one-shot; `up -d` on it returns once it is running, and the engine's
    # depends_on is what actually waits for it to exit 0.
    "${COMPOSE[@]}" up -d --build engine web
    wait_for_ready
    report
    ;;
  down)
    "${COMPOSE[@]}" down --remove-orphans
    ;;
  clean)
    "${COMPOSE[@]}" down --remove-orphans --volumes
    ;;
  logs)
    "${COMPOSE[@]}" logs -f engine
    ;;
  *)
    echo "usage: scripts/stack.sh [up [--skip-build] | down | clean | logs]" >&2
    exit 2
    ;;
esac
