#!/usr/bin/env bash
# Exercise the real supported launcher against a disposable Docker project.
set -euo pipefail
umask 077
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
image=${1:-postgres:17-alpine}
work=$(mktemp -d)
pid=
stop_app() {
    if [[ -n $pid ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; pid=; fi
}
cleanup() {
    local rc=$?
    stop_app
    if [[ -r $work/.devflow/local/project-id ]]; then
        local project
        IFS= read -r project < "$work/.devflow/local/project-id"
        if [[ $project =~ ^[a-f0-9]{16}$ ]]; then
            DEVFLOW_POSTGRES_IMAGE="$image" DEVFLOW_LOCAL_DB_PASSWORD_FILE="$work/.devflow/local/postgres-password" \
                docker compose --env-file /dev/null --project-name "devflow-$project" \
                --file "$work/compose.postgres.yaml" down --volumes >/dev/null 2>&1 || true
        fi
    fi
    if (( rc != 0 )) && [[ -f $work/server.log ]]; then tail -n 40 "$work/server.log" >&2; fi
    rm -rf "$work"
}
trap cleanup EXIT
mkdir "$work/scripts"
cp "$root/scripts/run-local.sh" "$work/scripts/"
cp "$root/compose.postgres.yaml" "$root/build.gradle" "$root/settings.gradle" "$root/gradlew" "$work/"
cp -R "$root/gradle" "$root/src" "$work/"
cd "$work"
export DEVFLOW_HTTP_PORT
DEVFLOW_HTTP_PORT=$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')
url="http://127.0.0.1:$DEVFLOW_HTTP_PORT"
start_app() {
    bash scripts/run-local.sh "$image" > "$work/server.log" 2>&1 &
    pid=$!
    for ((attempt=0; attempt<210; attempt++)); do
        kill -0 "$pid" 2>/dev/null || break
        if curl --noproxy '*' -fsS -m 1 "$url/health" 2>/dev/null | jq -e '.status == "UP"' >/dev/null; then
            return
        fi
        sleep 1
    done
    printf 'Local launcher did not become ready.\n' >&2
    exit 1
}
api() {
    curl -q --noproxy '*' --silent --show-error --fail --max-time 10 -H 'X-DevFlow-Local: 1' "$@"
}
status() {
    curl -q --noproxy '*' -s -o /dev/null -w '%{http_code}' "$@"
}
start_app
[[ ! -e .devflow/local/operator-token ]]
[[ $(status "$url/api/templates") == 403 ]]
[[ $(status -H 'X-DevFlow-Local: 1' -H 'Origin: https://example.invalid' "$url/api/templates") == 403 ]]
[[ $(status -H 'X-DevFlow-Local: 1' -H "Host: example.invalid:$DEVFLOW_HTTP_PORT" "$url/api/templates") == 403 ]]
[[ $(status -H 'X-DevFlow-Local: 1' -H 'Forwarded: for=127.0.0.1' "$url/api/templates") == 403 ]]
[[ $(status -H 'X-DevFlow-Local: 1' -X POST "$url/api/ci/evidence") == 401 ]]
curl --noproxy '*' -fsS "$url/operator/access-mode" | jq -e '.localOperator == true' >/dev/null
curl --noproxy '*' -fsS "$url/operator" -o "$work/operator.html"
grep -q '<title>DevFlow' "$work/operator.html"
api "$url/api/capabilities" | jq -e '.requirementsDraftAvailable == false' >/dev/null
api -H 'Content-Type: application/json' --data \
    '{"process":"local-db-smoke","version":1,"steps":["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","CI","REVIEW"]}' \
    "$url/api/templates" | jq -e '.process == "local-db-smoke"' >/dev/null
if [[ ${DEVFLOW_VERIFY_LOCAL_UI:-false} == true ]]; then
    DEVFLOW_UI_URL="$url" node "$root/scripts/smoke-local-ui.cjs"
fi
stop_app
bash scripts/run-local.sh --stop
printf 'legacy-token-kept-unmodified\n' > .devflow/local/operator-token
start_app
[[ $(cat .devflow/local/operator-token) == legacy-token-kept-unmodified ]]
api "$url/api/templates" | jq -e 'any(.[]; .process == "local-db-smoke")' >/dev/null
printf 'Local launcher smoke passed: Docker PostgreSQL, loopback-only panel without login, and durable database.\n'
