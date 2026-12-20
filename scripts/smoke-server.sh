#!/usr/bin/env bash
# Exercises the packaged HTTP server across two JVMs against a disposable PostgreSQL DB.
set -euo pipefail

repo_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
jar=${1:-"$repo_dir/build/libs/devflow-0.1.0-SNAPSHOT.jar"}
if [[ $# -gt 1 || ! -f $jar ]]; then
    printf 'Usage: %s [path-to-packaged-devflow.jar]\n' "$0" >&2
    printf 'Build with: ./gradlew clean check bootJar\n' >&2
    exit 2
fi
: "${DEVFLOW_DB_URL:?Set DEVFLOW_DB_URL to a disposable PostgreSQL JDBC database}"
: "${DEVFLOW_DB_USER:?Set DEVFLOW_DB_USER}"
: "${DEVFLOW_DB_PASSWORD:?Set DEVFLOW_DB_PASSWORD}"
: "${DEVFLOW_API_TOKEN:?Set DEVFLOW_API_TOKEN}"
if [[ $DEVFLOW_DB_URL != jdbc:postgresql:* || ! $DEVFLOW_API_TOKEN =~ ^[A-Za-z0-9_-]{32,128}$ ]]; then
    printf 'Expected a jdbc:postgresql: URL and a token of 32–128 ASCII letters, digits, underscores or hyphens.\n' >&2
    exit 2
fi
for tool in java curl jq; do
    command -v "$tool" >/dev/null || { printf 'Missing %s\n' "$tool" >&2; exit 2; }
done

port=${DEVFLOW_SMOKE_PORT:-18080}
if [[ ! $port =~ ^[1-9][0-9]{0,4}$ ]] || (( port > 65535 )); then
    printf 'DEVFLOW_SMOKE_PORT must be a TCP port from 1 to 65535.\n' >&2
    exit 2
fi
base="http://127.0.0.1:$port"
work=$(mktemp -d "${TMPDIR:-/tmp}/devflow-server-smoke.XXXXXXXX")
pid=
stop_server() {
    if [[ -n $pid ]]; then
        kill "$pid" 2>/dev/null || true
        wait "$pid" 2>/dev/null || true
        pid=
    fi
}
cleanup() {
    stop_server
    rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

start_server() {
    local attempt worker=${1:-true}
    if curl --silent --noproxy '*' --max-time 1 -o /dev/null "$base/health"; then
        printf 'Port %s already serves HTTP; choose another DEVFLOW_SMOKE_PORT.\n' "$port" >&2
        exit 1
    fi
    java -jar "$jar" --spring.profiles.active=server --server.address=127.0.0.1 "--server.port=$port" "--devflow.worker.enabled=$worker" \
        >"$work/server.log" 2>&1 &
    pid=$!
    for ((attempt=0; attempt<60; attempt++)); do
        if ! kill -0 "$pid" 2>/dev/null; then
            break
        fi
        if curl --silent --fail --noproxy '*' --max-time 1 -o /dev/null "$base/health"; then
            return
        fi
        sleep 1
    done
    printf 'Server did not become ready on %s.\n' "$base" >&2
    cat "$work/server.log" >&2
    exit 1
}

request() {
    local expected=$1 method=$2 path=$3 body=${4:-} auth=${5:-yes} status
    local -a opts=(--silent --show-error --noproxy '*' --max-time 15 --request "$method"
        --output "$work/response.json" --write-out '%{http_code}')
    if [[ -n $body ]]; then
        opts+=(--header 'Content-Type: application/json' --data "$body")
    fi
    if [[ $auth == yes ]]; then
        # Avoid putting the bearer token in the curl command line.
        status=$(printf 'header = "Authorization: Bearer %s"\n' "$DEVFLOW_API_TOKEN" |
            curl --config - "${opts[@]}" "$base$path")
    else
        status=$(curl "${opts[@]}" "$base$path")
    fi
    if [[ $status != "$expected" ]]; then
        printf '%s %s: expected HTTP %s, got %s\n' "$method" "$path" "$expected" "$status" >&2
        cat "$work/response.json" >&2
        exit 1
    fi
    cat "$work/response.json"
}

assert_json() {
    local response=$1 filter=$2
    if ! jq -e "$filter" <<<"$response" >/dev/null; then
        printf 'Expected JSON matching %s, got:\n%s\n' "$filter" "$response" >&2
        exit 1
    fi
}

wait_for_job() {
    local id=$1 revision=$2 response attempt
    for ((attempt=0; attempt<30; attempt++)); do
        response=$(request 200 GET "/api/runs/$id/jobs")
        if jq -e --argjson revision "$revision" '.status == "SUCCEEDED" and .revision == $revision'                 <<<"$response" >/dev/null; then
            assert_json "$response" '(.result | fromjson | .kind == "SIMULATION_ONLY" and .codeOrCiVerified == false)'
            return
        fi
        sleep 1
    done
    printf 'Review handoff did not complete: %s\n' "$response" >&2
    exit 1
}

template() {
    jq -cn --arg process "$1" --argjson version "$2" --argjson steps "$3" '{process:$process,version:$version,steps:$steps}'
}

new_run() {
    request 201 POST /api/runs "$(jq -cn --arg process "$1" '{process:$process,request:"Show order totals"}')"
}

# Namespaced template data makes reruns safe without dropping tables or touching existing runs.
suffix="$(date +%s)-$BASHPID-$RANDOM"
feature="feature-smoke-$suffix"
hotfix="hotfix-smoke-$suffix"
v1='["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","CI","REVIEW"]'
v2='["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","UX_CHECK","CI","REVIEW"]'
short='["PLAN","IMPLEMENT","CI","REVIEW"]'

start_server false
request 200 GET /health '' no >/dev/null
request 401 POST /api/runs '{"process":"feature","request":"Unauthenticated request"}' no >/dev/null
request 404 GET /api/runs/00000000-0000-0000-0000-000000000000 >/dev/null
request 201 POST /api/templates "$(template "$feature" 1 "$v1")" >/dev/null
request 201 POST /api/templates "$(template "$hotfix" 1 "$short")" >/dev/null
run=$(new_run "$feature")
assert_json "$run" '.version == 1 and .revision == 1 and .status == "WAITING_REQUIREMENTS"'
id=$(jq -er '.id | select(type == "string" and length > 0)' <<<"$run")
request 401 GET "/api/runs/$id" '' no >/dev/null
request 201 POST /api/templates "$(template "$feature" 2 "$v2")" >/dev/null
revised=$(request 200 POST "/api/runs/$id/revisions" '{"revision":1,"request":"Show totals for the current customer only"}')
assert_json "$revised" '.version == 1 and .revision == 2 and .status == "WAITING_REQUIREMENTS"'
request 204 GET "/api/runs/$id/jobs" >/dev/null

queued=$(new_run "$hotfix")
queued_id=$(jq -er '.id' <<<"$queued")
queued_job=$(request 200 GET "/api/runs/$queued_id/jobs")
assert_json "$queued_job" '.revision == 1 and .status == "PENDING"'
request 409 POST "/api/runs/$queued_id/decisions" '{"revision":1,"decision":"APPROVE_REVIEW"}' >/dev/null

stop_server
start_server
wait_for_job "$queued_id" 1
request 200 POST "/api/runs/$queued_id/decisions" '{"revision":1,"decision":"APPROVE_REVIEW"}' >/dev/null
restored=$(request 200 GET "/api/runs/$id")
assert_json "$restored" '.version == 1 and .revision == 2 and .status == "WAITING_REQUIREMENTS" and .request == "Show totals for the current customer only"'
request 409 POST "/api/runs/$id/decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
unmodified=$(request 200 GET "/api/runs/$id")
assert_json "$unmodified" '.version == 1 and .revision == 2 and .status == "WAITING_REQUIREMENTS"'
approved=$(request 200 POST "/api/runs/$id/decisions" '{"revision":2,"decision":"APPROVE_REQUIREMENTS"}')
assert_json "$approved" '.status == "WAITING_REVIEW" and .requirementsApprovedRevision == 2 and (.executed | index("UX_CHECK") == null)'
request 409 POST "/api/runs/$id/decisions" '{"revision":1,"decision":"APPROVE_REVIEW"}' >/dev/null
wait_for_job "$id" 2
finished=$(request 200 POST "/api/runs/$id/decisions" '{"revision":2,"decision":"APPROVE_REVIEW"}')
assert_json "$finished" '.status == "SIMULATION_COMPLETE" and .reviewApprovedRevision == 2'

latest=$(new_run "$feature")
assert_json "$latest" '.version == 2 and .revision == 1 and .status == "WAITING_REQUIREMENTS"'
latest_id=$(jq -er '.id | select(type == "string" and length > 0)' <<<"$latest")
latest_approved=$(request 200 POST "/api/runs/$latest_id/decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}')
assert_json "$latest_approved" '.status == "WAITING_REVIEW" and (.executed | index("UX_CHECK") != null)'

fix=$(new_run "$hotfix")
assert_json "$fix" '.version == 1 and .revision == 1 and .status == "WAITING_REVIEW" and .requirementsApprovedRevision == null'
fix_id=$(jq -er '.id | select(type == "string" and length > 0)' <<<"$fix")
wait_for_job "$fix_id" 1
fix_done=$(request 200 POST "/api/runs/$fix_id/decisions" '{"revision":1,"decision":"APPROVE_REVIEW"}')
assert_json "$fix_done" '.status == "SIMULATION_COMPLETE" and .reviewApprovedRevision == 1'

request 409 POST "/api/runs/$id/decisions" '{"revision":2,"decision":"APPROVE_REVIEW"}' >/dev/null
stop_server
start_server
audit=$(request 200 GET "/api/runs/$id/decisions")
assert_json "$audit" 'length == 2 and .[0].revision == 2 and .[0].decision == "APPROVE_REQUIREMENTS" and .[1].decision == "APPROVE_REVIEW" and (.[0].operator | length > 0) and .[1].at != null'

# Operator-confirmed rules have immutable history and are pinned to new run revisions.
guidance="Use Gradle for $suffix"
rule=$(request 201 POST /api/project-memory "$(jq -cn --arg guidance "$guidance" \
    '{guidance:$guidance,source:"Smoke operator decision",enabled:true}')")
rule_id=$(jq -er '.id' <<<"$rule")
request 401 GET /api/project-memory '' no >/dev/null
memory_run=$(new_run "$feature")
memory_id=$(jq -er '.id' <<<"$memory_run")
request 200 GET "/api/runs/$memory_id/project-memory?revision=1" |
    jq -e --arg rule "$rule_id" --arg guidance "$guidance" \
        'any(.[]; .id == $rule and .version == 1 and .guidance == $guidance)' >/dev/null
request 200 GET "/api/runs/$id/project-memory?revision=2" |
    jq -e --arg rule "$rule_id" 'all(.[]; .id != $rule)' >/dev/null
change='{"version":1,"guidance":"Use Gradle wrapper only","source":"Updated operator decision","enabled":true}'
request 200 POST "/api/project-memory/$rule_id" "$change" >/dev/null
request 409 POST "/api/project-memory/$rule_id" "$change" >/dev/null
stop_server
start_server
request 200 GET "/api/project-memory/$rule_id" |
    jq -e --arg guidance "$guidance" 'length == 2 and .[0].version == 2
        and .[1].guidance == $guidance and .[1].confirmedAt != null' >/dev/null
request 200 GET "/api/runs/$memory_id/project-memory?revision=1" |
    jq -e --arg rule "$rule_id" 'any(.[]; .id == $rule and .version == 1)' >/dev/null
request 200 POST "/api/runs/$memory_id/revisions" '{"revision":1,"request":"Clarify order totals"}' >/dev/null
request 200 GET "/api/runs/$memory_id/project-memory?revision=2" |
    jq -e --arg rule "$rule_id" 'any(.[]; .id == $rule and .version == 2)' >/dev/null
request 409 GET "/api/runs/$memory_id/project-memory?revision=1" >/dev/null
request 200 POST "/api/project-memory/$rule_id" \
    '{"version":2,"guidance":"Use Gradle wrapper only","source":"Disabled at end of smoke","enabled":false}' >/dev/null
after_disable=$(new_run "$feature")
after_disable_id=$(jq -er '.id' <<<"$after_disable")
request 200 GET "/api/runs/$after_disable_id/project-memory?revision=1" |
    jq -e --arg rule "$rule_id" 'all(.[]; .id != $rule)' >/dev/null

printf 'Server smoke passed: bearer auth, restart persistence, immutable versions, stale decisions, durable audit, queued work and both routes, versioned project rules and pinned snapshots.\n'
