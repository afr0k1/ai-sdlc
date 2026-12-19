#!/usr/bin/env bash
# Runs the isolated fixture, submits its real JUnit report from the host, and verifies the gate.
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
for tool in bash java curl jq git docker; do
    command -v "$tool" >/dev/null || { printf 'Missing %s\n' "$tool" >&2; exit 2; }
done
port=${DEVFLOW_SMOKE_PORT:-18080}
if [[ ! $port =~ ^[1-9][0-9]{0,4}$ ]] || (( port > 65535 )); then
    printf 'DEVFLOW_SMOKE_PORT must be a TCP port from 1 to 65535.\n' >&2
    exit 2
fi

base="http://127.0.0.1:$port"
work=$(mktemp -d "${TMPDIR:-/tmp}/devflow-runner-smoke.XXXXXXXX")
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
    local attempt
    if curl --silent --noproxy '*' --max-time 1 -o /dev/null "$base/health"; then
        printf 'Port %s already serves HTTP; choose another DEVFLOW_SMOKE_PORT.\n' "$port" >&2
        exit 1
    fi
    java -jar "$jar" --spring.profiles.active=server --server.address=127.0.0.1 "--server.port=$port" \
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
        opts+=(--header 'Content-Type: application/json' --data-binary "$body")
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

sha=$(git -C "$root" rev-parse --verify 'HEAD^{commit}')
if [[ ! $sha =~ ^[0-9a-f]{40}([0-9a-f]{24})?$ ]]; then
    printf 'Expected a full lowercase commit SHA for the checked-out revision.\n' >&2
    exit 2
fi
wrong_sha=$(printf '%0*d' "${#sha}" 0)
if [[ $wrong_sha == "$sha" ]]; then
    wrong_sha=$(printf '%0*d' "${#sha}" 1)
fi

process="feature-runner-smoke-$(date +%s)-$BASHPID-$RANDOM"
test1='OrderFilterTest#filtersByOwnerAndStatus()'
test2='OrderFilterTest#clearingStatusStillLimitsToOwner()'

start_server
template=$(jq -cn --arg process "$process" \
    '{process:$process,version:1,steps:["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","CI","REVIEW"]}')
request 201 operator POST /api/templates "$template" >/dev/null
run=$(request 201 operator POST /api/runs "$(jq -cn --arg process "$process" \
    '{process:$process,request:"Show only the customer orders after filtering or clearing status"}')")
assert_json "$run" '.evidenceRequired == true and .revision == 1 and .status == "WAITING_REQUIREMENTS"'
run_id=$(jq -er '.id | select(type == "string" and length > 0)' <<<"$run")
path="/api/runs/$run_id"
request 200 operator POST "$path/decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
wait_for_job "$run_id" 1

contract=$(jq -cn --arg commit "$sha" --arg test1 "$test1" --arg test2 "$test2" \
    '{revision:1,commit:$commit,criteria:[{id:"AC-1",tests:[$test1]},{id:"AC-2",tests:[$test2]}]}')
bound=$(request 200 operator POST "$path/evidence-contract" "$contract")
assert_json "$bound" '.contract.revision == 1 and .contract.commit == $sha and .report == null' --arg sha "$sha"
review=$(jq -cn --arg commit "$sha" '{revision:1,decision:"APPROVE_REVIEW",commit:$commit}')
request 409 operator POST "$path/decisions" "$review" >/dev/null

artifacts="$work/pilot"
# Neither server credentials nor evidence-upload credentials are needed in the runner.
(
    cd "$root"
    env -u DEVFLOW_GITHUB_TOKEN -u DEVFLOW_API_TOKEN -u DEVFLOW_CI_TOKEN -u DEVFLOW_DB_URL -u DEVFLOW_DB_USER -u DEVFLOW_DB_PASSWORD \
        bash scripts/run-pilot-tests.sh "$sha" "$artifacts"
)
report="$artifacts/TEST-junit-jupiter.xml"
if [[ ! -s $report || ! -f $artifacts/commit.txt || $(cat "$artifacts/commit.txt") != "$sha" ]]; then
    printf 'Isolated runner did not produce JUnit XML and the expected commit metadata.\n' >&2
    exit 1
fi

make_submission() {
    jq -cn --arg runId "$run_id" --arg commit "$1" --rawfile junitXml "$report" \
        '{runId:$runId,revision:1,commit:$commit,junitXml:$junitXml}' >"$work/submission.json"
}

make_submission "$wrong_sha"
request 409 ci POST /api/ci/evidence "@$work/submission.json" >/dev/null
make_submission "$sha"
request 401 operator POST /api/ci/evidence "@$work/submission.json" >/dev/null
evidence=$(request 200 ci POST /api/ci/evidence "@$work/submission.json")
assert_json "$evidence" '
    .report.passed == true and .report.origin == "CI_TOKEN" and .report.commit == $sha and
    [.report.criteria[] | {id, passed, tests: [.tests[] | {test, status}]}] ==
        [{id:"AC-1",passed:true,tests:[{test:$test1,status:"PASSED"}]},
         {id:"AC-2",passed:true,tests:[{test:$test2,status:"PASSED"}]}]
' --arg sha "$sha" --arg test1 "$test1" --arg test2 "$test2"

wrong_review=$(jq -cn --arg commit "$wrong_sha" '{revision:1,decision:"APPROVE_REVIEW",commit:$commit}')
request 409 operator POST "$path/decisions" "$wrong_review" >/dev/null
closed=$(request 200 operator POST "$path/decisions" "$review")
assert_json "$closed" '.status == "SIMULATION_COMPLETE" and .reviewApprovedRevision == 1'

stop_server
start_server
persisted=$(request 200 operator GET "$path/evidence")
assert_json "$persisted" '.report.passed == true and .report.commit == $sha' --arg sha "$sha"
audit=$(request 200 operator GET "$path/decisions")
assert_json "$audit" '
    length == 2 and last.decision == "APPROVE_REVIEW" and last.commit == $sha and last.revision == 1
' --arg sha "$sha"

printf 'Pilot runner smoke passed: both isolated tests gated review of the exact commit, with durable audit.\n'
