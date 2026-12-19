#!/usr/bin/env bash
# Exercises the evidence gate in two JVMs against a disposable PostgreSQL database.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
jar=${1:-"$root/build/libs/devflow-0.1.0-SNAPSHOT.jar"}
if [[ $# -gt 1 || ! -f $jar ]]; then
    printf 'Usage: %s [path-to-packaged-devflow.jar]\n' "$0" >&2
    printf 'Build with: ./gradlew clean check bootJar\n' >&2
    exit 2
fi
: "${DEVFLOW_DB_URL:?Set DEVFLOW_DB_URL to a disposable PostgreSQL JDBC database}"
: "${DEVFLOW_DB_USER:?Set DEVFLOW_DB_USER}"
: "${DEVFLOW_DB_PASSWORD:?Set DEVFLOW_DB_PASSWORD}"
: "${DEVFLOW_API_TOKEN:?Set the operator DEVFLOW_API_TOKEN}"
: "${DEVFLOW_CI_TOKEN:?Set the separate DEVFLOW_CI_TOKEN}"
valid_token='^[A-Za-z0-9_-]{32,128}$'
if [[ $DEVFLOW_DB_URL != jdbc:postgresql:* || ! $DEVFLOW_API_TOKEN =~ $valid_token ||
    ! $DEVFLOW_CI_TOKEN =~ $valid_token || $DEVFLOW_CI_TOKEN == "$DEVFLOW_API_TOKEN" ]]; then
    printf 'Expected a jdbc:postgresql: URL and two distinct tokens of 32–128 ASCII letters, digits, underscores or hyphens.\n' >&2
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
work=$(mktemp -d "${TMPDIR:-/tmp}/devflow-evidence-smoke.XXXXXXXX")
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
    local attempt configured_ci=${1:-yes}
    if curl --silent --noproxy '*' --max-time 1 -o /dev/null "$base/health"; then
        printf 'Port %s already serves HTTP; choose another DEVFLOW_SMOKE_PORT.\n' "$port" >&2
        exit 1
    fi
    local server_token=$DEVFLOW_CI_TOKEN
    if [[ $configured_ci == no ]]; then
        server_token=
    fi
    DEVFLOW_CI_TOKEN=$server_token java -jar "$jar" --spring.profiles.active=server --server.address=127.0.0.1 "--server.port=$port" \
        --devflow.worker.enabled=true >"$work/server.log" 2>&1 &
    pid=$!
    for ((attempt=0; attempt<60; attempt++)); do
        kill -0 "$pid" 2>/dev/null || break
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
    local expected=$1 actor=$2 method=$3 path=$4 body=${5:-} status token
    local -a opts=(--silent --show-error --noproxy '*' --max-time 15 --request "$method"
        --output "$work/response.json" --write-out '%{http_code}')
    if [[ -n $body ]]; then
        opts+=(--header 'Content-Type: application/json' --data "$body")
    fi
    case "$actor" in
        operator) token=$DEVFLOW_API_TOKEN ;;
        ci) token=$DEVFLOW_CI_TOKEN ;;
        none) token= ;;
        *) printf 'Unexpected smoke actor: %s\n' "$actor" >&2; exit 2 ;;
    esac
    if [[ -n $token ]]; then
        # Avoid putting token values in process arguments.
        status=$(printf 'header = "Authorization: Bearer %s"\n' "$token" |
            curl --config - "${opts[@]}" "$base$path")
    else
        status=$(curl "${opts[@]}" "$base$path")
    fi
    if [[ $status != "$expected" ]]; then
        printf '%s %s as %s: expected HTTP %s, got %s\n' "$method" "$path" "$actor" "$expected" "$status" >&2
        cat "$work/response.json" >&2
        exit 1
    fi
    cat "$work/response.json"
}

assert_json() {
    local response=$1 filter=$2
    shift 2
    if ! jq -e "$@" "$filter" <<<"$response" >/dev/null; then
        printf 'Expected JSON matching %s, got:\n%s\n' "$filter" "$response" >&2
        exit 1
    fi
}

wait_for_job() {
    local id=$1 revision=$2 response attempt
    for ((attempt=0; attempt<30; attempt++)); do
        response=$(request 200 operator GET "/api/runs/$id/jobs")
        if jq -e --argjson revision "$revision" '.status == "SUCCEEDED" and .revision == $revision' \
            <<<"$response" >/dev/null; then
            return
        fi
        sleep 1
    done
    printf 'Review handoff did not complete: %s\n' "$response" >&2
    exit 1
}

contract() {
    jq -cn --argjson revision "$1" --arg commit "$2" --arg test "${3:-example.OrderTest#filters}" \
        '{revision:$revision,commit:$commit,criteria:[{id:"AC-1",tests:[$test]}]}'
}

submission() {
    jq -cn --arg runId "$run_id" --argjson revision "$1" --arg commit "$2" --arg junitXml "$3" \
        '{runId:$runId,revision:$revision,commit:$commit,junitXml:$junitXml}'
}

review() {
    jq -cn --argjson revision "$1" --arg commit "$2" \
        '{revision:$revision,decision:"APPROVE_REVIEW",commit:$commit}'
}

process="feature-evidence-smoke-$(date +%s)-$BASHPID-$RANDOM"
sha1=1111111111111111111111111111111111111111
sha2=2222222222222222222222222222222222222222
pass_xml='<testsuite><testcase classname="example.OrderTest" name="filters"/></testsuite>'
fail_xml='<testsuite><testcase classname="example.OrderTest" name="filters"><failure/></testcase></testsuite>'
ci_path=/api/ci/evidence

start_server
request 200 none GET /health >/dev/null
template=$(jq -cn --arg process "$process" \
    '{process:$process,version:1,steps:["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","CI","REVIEW"]}')
request 201 operator POST /api/templates "$template" >/dev/null
started=$(request 201 operator POST /api/runs "$(jq -cn --arg process "$process" '{process:$process,request:"Show only the customer orders"}')")
run_id=$(jq -er '.id | select(type == "string" and length > 0)' <<<"$started")
path="/api/runs/$run_id"
request 204 operator GET "$path/evidence" >/dev/null
request 401 ci GET "$path/evidence" >/dev/null
request 401 ci POST "$path/evidence-contract" "$(contract 1 "$sha1")" >/dev/null
request 200 operator POST "$path/decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
wait_for_job "$run_id" 1
request 409 operator POST "$path/decisions" "$(review 1 "$sha1")" >/dev/null

bound=$(request 200 operator POST "$path/evidence-contract" "$(contract 1 "$sha1")")
assert_json "$bound" '.contract.revision == 1 and .contract.commit == $sha and .report == null' --arg sha "$sha1"
request 409 operator POST "$path/evidence-contract" "$(contract 1 "$sha1" 'example.OrderTest#other')" >/dev/null
request 409 operator POST "$path/decisions" "$(review 1 "$sha1")" >/dev/null
request 401 none POST "$ci_path" "$(submission 1 "$sha1" "$pass_xml")" >/dev/null
request 401 operator POST "$ci_path" "$(submission 1 "$sha1" "$pass_xml")" >/dev/null
request 409 ci POST "$ci_path" "$(submission 1 "$sha2" "$pass_xml")" >/dev/null

failed=$(request 200 ci POST "$ci_path" "$(submission 1 "$sha1" "$fail_xml")")
assert_json "$failed" '.report.origin == "CI_TOKEN" and .report.passed == false and .report.criteria[0].tests[0].status == "FAILED"'
replayed=$(request 200 ci POST "$ci_path" "$(submission 1 "$sha1" "$fail_xml")")
assert_json "$replayed" '.report.origin == "CI_TOKEN" and .report.passed == false'
request 409 operator POST "$path/decisions" "$(review 1 "$sha1")" >/dev/null
request 409 ci POST "$ci_path" "$(submission 1 "$sha1" "$pass_xml")" >/dev/null

# An existing strict run must not fall back to simulation-only review when the CI token disappears.
stop_server
start_server no
pinned=$(request 200 operator GET "$path")
assert_json "$pinned" '.evidenceRequired == true and .revision == 1'
request 409 operator POST "$path/decisions" "$(review 1 "$sha1")" >/dev/null
request 401 ci POST "$ci_path" "$(submission 1 "$sha1" "$fail_xml")" >/dev/null
stop_server
start_server

revised=$(request 200 operator POST "$path/revisions" '{"revision":1,"request":"Show customer orders with totals"}')
assert_json "$revised" '.revision == 2 and .status == "WAITING_REQUIREMENTS"'
request 204 operator GET "$path/evidence" >/dev/null
request 409 ci POST "$ci_path" "$(submission 1 "$sha1" "$fail_xml")" >/dev/null
request 409 operator POST "$path/evidence-contract" "$(contract 1 "$sha1")" >/dev/null
request 200 operator POST "$path/decisions" '{"revision":2,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
wait_for_job "$run_id" 2
request 200 operator POST "$path/evidence-contract" "$(contract 2 "$sha2")" >/dev/null
passed=$(request 200 ci POST "$ci_path" "$(submission 2 "$sha2" "$pass_xml")")
assert_json "$passed" '.contract.revision == 2 and .report.revision == 2 and .report.commit == $sha and .report.origin == "CI_TOKEN" and .report.passed == true' --arg sha "$sha2"
request 401 ci POST "$path/decisions" "$(review 2 "$sha2")" >/dev/null

stop_server
start_server
stored=$(request 200 operator GET "$path/evidence")
assert_json "$stored" '.contract.revision == 2 and .contract.commit == $sha and .report.commit == $sha and .report.origin == "CI_TOKEN" and .report.passed == true' --arg sha "$sha2"
request 409 operator POST "$path/decisions" "$(review 2 "$sha1")" >/dev/null
finished=$(request 200 operator POST "$path/decisions" "$(review 2 "$sha2")")
assert_json "$finished" '.status == "SIMULATION_COMPLETE" and .reviewApprovedRevision == 2'
decisions=$(request 200 operator GET "$path/decisions")
assert_json "$decisions" 'last.commit == $sha and last.revision == 2' --arg sha "$sha2"

printf 'Evidence server smoke passed: scope separation, stale or failed evidence rejected, persisted passing CI evidence gates review.\n'
