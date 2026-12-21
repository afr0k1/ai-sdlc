#!/usr/bin/env bash
# Start the local server with a checkout-specific Docker PostgreSQL volume.
set -euo pipefail
umask 077

fail() { printf 'DevFlow: %s\n' "$*" >&2; exit 2; }
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
cd "$root"
state="$root/.devflow/local"
[[ $# == 1 ]] || fail 'Usage: scripts/run-local.sh POSTGRES_IMAGE | --stop'
[[ ! -L "$state" && ! -L "$root/.devflow" ]] ||
    fail '.devflow/local must not be a symbolic link.'

mode=start
image=$1
if [[ $image == --stop ]]; then
    mode=stop
    [[ -d $state ]] || exit 0
    [[ -f $state/image && ! -L $state/image ]] || fail 'No saved local image.'
    IFS= read -r image < "$state/image"
fi
[[ $image =~ ^[[:alnum:]][[:alnum:]./:@_-]{0,299}$ ]] ||
    fail 'Pass a Docker image name, for example postgres:17-alpine.'
command -v docker >/dev/null && docker compose version >/dev/null 2>&1 ||
    fail 'Start Docker Desktop (or install Docker Engine with Docker Compose v2).'
docker info --format '{{.ServerVersion}}' >/dev/null 2>&1 ||
    fail 'Docker is not running or its daemon is not reachable.'

if [[ $mode == start ]]; then
    java_bin=java
    if [[ -n ${JAVA_HOME:-} ]]; then java_bin="$JAVA_HOME/bin/java"; fi
    command -v "$java_bin" >/dev/null || fail 'Install JDK 21 or set JAVA_HOME.'
    command -v openssl >/dev/null || fail 'OpenSSL is required to generate local credentials.'
    http_port=${DEVFLOW_HTTP_PORT:-18080}
    [[ $http_port =~ ^[1-9][0-9]{0,4}$ ]] && (( http_port <= 65535 )) ||
        fail 'DEVFLOW_HTTP_PORT must be a port from 1 to 65535.'
    mkdir -p "$root/.devflow"
    if mkdir "$state" 2>/dev/null; then
        openssl rand -hex 32 > "$state/postgres-password"
        openssl rand -hex 32 > "$state/operator-token"
        openssl rand -hex 8 > "$state/project-id"
    fi
fi
for key in postgres-password operator-token project-id; do
    [[ -f $state/$key && ! -L $state/$key ]] || fail 'Local credentials are incomplete. Existing data was not touched.'
done
IFS= read -r project < "$state/project-id"
[[ $project =~ ^[a-f0-9]{16}$ ]] || fail 'Invalid local Docker project ID.'

export DEVFLOW_POSTGRES_IMAGE="$image"
export DEVFLOW_LOCAL_DB_PASSWORD_FILE="$state/postgres-password"
compose=(docker compose --env-file /dev/null --project-name "devflow-$project" --file "$root/compose.postgres.yaml")
if [[ $mode == stop ]]; then
    "${compose[@]}" stop postgres
    exit 0
fi

IFS= read -r db_password < "$state/postgres-password"
IFS= read -r api_token < "$state/operator-token"
[[ $db_password =~ ^[a-f0-9]{64}$ && $api_token =~ ^[a-f0-9]{64}$ ]] ||
    fail 'Invalid local credentials. Existing data was not touched.'
# Reuse the Wrapper's incremental build so edits are included on every launch.
./gradlew --no-daemon bootJar
[[ ! -L $state/image ]] || fail 'The saved image file must not be a symbolic link.'
printf '%s\n' "$image" > "$state/image"
"${compose[@]}" up -d --wait --wait-timeout 120 postgres ||
    fail 'PostgreSQL did not reach readiness. The data volume was not removed.'
address=$("${compose[@]}" port postgres 5432)
[[ $address =~ ^127\.0\.0\.1:([1-9][0-9]{0,4})$ ]] ||
    fail 'PostgreSQL did not publish a single loopback port.'
db_port=${BASH_REMATCH[1]}
(( db_port <= 65535 )) || fail 'Invalid PostgreSQL port.'
export DEVFLOW_DB_URL="jdbc:postgresql://127.0.0.1:$db_port/devflow"
export DEVFLOW_DB_USER=devflow DEVFLOW_DB_PASSWORD="$db_password" DEVFLOW_API_TOKEN="$api_token"
printf 'Panel: http://127.0.0.1:%s/operator\nToken file: .devflow/local/operator-token\n' "$http_port"
exec "$java_bin" -jar build/libs/devflow-0.1.0-SNAPSHOT.jar --spring.profiles.active=server \
    --server.address=127.0.0.1 "--server.port=$http_port"
