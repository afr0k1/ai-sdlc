#!/usr/bin/env bash
# Start the real loopback server without a CI/GitHub credential for the UI simulation.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
jar=$(realpath -- "${1:-$root/build/libs/devflow-0.1.0-SNAPSHOT.jar}")
: "${DEVFLOW_DB_URL:?Supply a disposable PostgreSQL database}"
: "${DEVFLOW_DB_USER:?Supply the PostgreSQL role}"
: "${DEVFLOW_DB_PASSWORD:?Supply the PostgreSQL password}"
: "${DEVFLOW_API_TOKEN:?Supply the operator smoke token}"
port=${DEVFLOW_SMOKE_PORT:-18090}
[[ $port =~ ^[1-9][0-9]{0,4}$ ]] && (( port <= 65535 ))
url="http://127.0.0.1:$port"
if curl --silent --noproxy '*' --max-time 1 -o /dev/null "$url/health"; then
    printf 'Port %s is already serving HTTP.\n' "$port" >&2
    exit 2
fi
work=$(mktemp -d)
pid=
cleanup() {
    if [[ -n $pid ]]; then
        kill "$pid" 2>/dev/null || true
        wait "$pid" 2>/dev/null || true
    fi
    rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
(cd "$work"; exec env DEVFLOW_CI_TOKEN= DEVFLOW_GITHUB_TOKEN= java -jar "$jar" --spring.profiles.active=server \
    "--server.port=$port" --server.address=127.0.0.1) >"$work/server.log" 2>&1 &
pid=$!
ready=false
for ((i=0;i<60;i++)); do
    kill -0 "$pid" 2>/dev/null || break
    if curl --silent --fail --noproxy '*' --max-time 1 -o /dev/null "$url/health"; then
        ready=true
        break
    fi
    sleep 1
done
if ! $ready; then
    cat "$work/server.log" >&2
    exit 1
fi
DEVFLOW_UI_URL="$url" DEVFLOW_UI_PROGRESS_DIR="$work/.devflow/autonomous" DEVFLOW_CI_TOKEN= DEVFLOW_GITHUB_TOKEN= timeout --kill-after=5s 110s node "$root/scripts/smoke-operator-ui.cjs"
