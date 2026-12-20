#!/usr/bin/env bash
# Registers and reviews an actual isolated, typed pilot candidate against PostgreSQL.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
if [[ $# != 4 && $# != 5 ]]; then
    printf 'Usage: %s FULL_BASE_SHA BACKEND_ARTIFACT_DIR FRONTEND_ARTIFACT_DIR FULLSTACK_ARTIFACT_DIR [FAILED_FULLSTACK_DIR]\n' "$0" >&2
    exit 2
fi
base_sha=$1
artifacts=$2
frontend_artifacts=$3
fullstack_artifacts=$4
failed_artifacts=${5:-}
jar="$root/build/libs/devflow-0.1.0-SNAPSHOT.jar"
if [[ ! -f $jar ]]; then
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
for tool in java curl jq git; do
    command -v "$tool" >/dev/null || { printf 'Missing %s\n' "$tool" >&2; exit 2; }
done
port=${DEVFLOW_SMOKE_PORT:-18080}
if [[ ! $port =~ ^[1-9][0-9]{0,4}$ ]] || (( port > 65535 )); then
    printf 'DEVFLOW_SMOKE_PORT must be a TCP port from 1 to 65535.\n' >&2
    exit 2
fi

base="http://127.0.0.1:$port"
work=$(mktemp -d "${TMPDIR:-/tmp}/devflow-candidate-smoke.XXXXXXXX")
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
    local -a rag=()
    if [[ -n ${DEVFLOW_SMOKE_MODEL_URL:-} ]]; then
        rag+=(--devflow.rag.enabled=true "--devflow.models.base-url=$DEVFLOW_SMOKE_MODEL_URL"
            --devflow.models.provider=openai-compatible --devflow.models.chat-model=test-chat
            --devflow.models.embedding-model=test-embed --DEVFLOW_MODEL_API_KEY=fixture-key)
    fi
    DEVFLOW_GITHUB_TOKEN= java -jar "$jar" --spring.profiles.active=server --server.address=127.0.0.1 "--server.port=$port" \
        --devflow.worker.enabled=true "${rag[@]}" >"$work/server.log" 2>&1 &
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

sha_pattern='^([0-9a-f]{40}|[0-9a-f]{64})$'
report="$artifacts/TEST-junit-jupiter.xml"
if [[ ! $base_sha =~ $sha_pattern || $base_sha != "$(git -C "$root" rev-parse --verify 'HEAD^{commit}')" ||
      ! -s $report || ! -s $artifacts/proposal.diff || ! -f $artifacts/base-commit.txt ||
      ! -f $artifacts/commit.txt || $(cat "$artifacts/base-commit.txt") != "$base_sha" ]]; then
    printf 'Expected the checked-out base SHA and a complete matching candidate artifact directory.\n' >&2
    exit 2
fi
candidate=$(cat "$artifacts/commit.txt")
if [[ ! $candidate =~ $sha_pattern || $candidate == "$base_sha" ]]; then
    printf 'Expected a separate complete candidate SHA.\n' >&2
    exit 2
fi
alternative=$(printf '%0*d' "${#candidate}" 0)
if [[ $alternative == "$base_sha" || $alternative == "$candidate" ]]; then
    alternative=$(printf '%0*d' "${#candidate}" 1)
fi

process="pilot-order-filter-smoke-$(date +%s)-$BASHPID-$RANDOM"
expected_tests='["OrderFilterTest#filtersByOwnerAndStatus()","OrderFilterTest#clearingStatusStillLimitsToOwner()","OrderFilterSortingTest#sortsFilteredOrdersById()"]'

start_server
template=$(jq -cn --arg process "$process" \
    '{process:$process,version:1,steps:["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","CI","REVIEW"]}')
request 201 operator POST /api/templates "$template" >/dev/null
run=$(request 201 operator POST /api/runs "$(jq -cn --arg process "$process" \
    '{process:$process,request:"Sort customer orders by ascending ID while preserving both filters"}')")
assert_json "$run" '.evidenceRequired == true and .revision == 1 and .status == "WAITING_REQUIREMENTS"'
run_id=$(jq -er '.id | select(type == "string" and length > 0)' <<<"$run")
path="/api/runs/$run_id"
candidate_body() {
    jq -cn --arg baseCommit "$base_sha" --arg candidateCommit "$1" \
        '{revision:1,baseCommit:$baseCommit,candidateCommit:$candidateCommit,direction:"ASC"}'
}
request 409 operator POST "$path/pilot-candidate" "$(candidate_body "$candidate")" >/dev/null
request 200 operator POST "$path/decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
wait_for_job "$run_id" 1
request 204 operator GET "$path/evidence" >/dev/null

different_contract=$(jq -cn --arg commit "$candidate" \
    '{revision:1,commit:$commit,criteria:[{id:"AC-1",tests:["OrderFilterTest#filtersByOwnerAndStatus()"]}]}')
request 409 operator POST "$path/evidence-contract" "$different_contract" >/dev/null
request 204 operator GET "$path/evidence" >/dev/null
request 401 ci POST "$path/pilot-candidate" "$(candidate_body "$candidate")" >/dev/null
registered=$(request 200 operator POST "$path/pilot-candidate" "$(candidate_body "$candidate")")
assert_json "$registered" '
    .contract.runId == $run and .contract.revision == 1 and .contract.commit == $candidate and .report == null and
    .contract.pilotCandidate.baseCommit == $base and .contract.pilotCandidate.direction == "ASC" and
    (.contract.criteria | length == 3 and all(.tests | length == 1)) and
    ([.contract.criteria[].tests[]] | sort) == ($tests | sort)
' --arg run "$run_id" --arg candidate "$candidate" --arg base "$base_sha" --argjson tests "$expected_tests"
request 409 operator POST "$path/evidence-contract" "$different_contract" >/dev/null
request 409 operator POST "$path/pilot-candidate" "$(candidate_body "$alternative")" >/dev/null

review() {
    jq -cn --arg commit "$1" '{revision:1,decision:"APPROVE_REVIEW",commit:$commit}'
}
publish_body=$(jq -cn --arg commit "$candidate" '{revision:1,commit:$commit}')
request 409 operator GET "$path/draft-pr" >/dev/null
request 409 operator POST "$path/draft-pr" "$publish_body" >/dev/null
request 409 operator POST "$path/decisions" "$(review "$candidate")" >/dev/null

make_submission() {
    jq -cn --arg runId "$run_id" --arg commit "$1" --rawfile junitXml "$report" \
        '{runId:$runId,revision:1,commit:$commit,junitXml:$junitXml}' >"$work/submission.json"
}
make_submission "$base_sha"
request 409 ci POST /api/ci/evidence "@$work/submission.json" >/dev/null
make_submission "$candidate"
request 401 operator POST /api/ci/evidence "@$work/submission.json" >/dev/null
evidence=$(request 200 ci POST /api/ci/evidence "@$work/submission.json")
assert_json "$evidence" '
    .report.passed == true and .report.origin == "CI_TOKEN" and .report.commit == $candidate and
    (.report.criteria | length == 3 and all(.passed)) and
    ([.report.criteria[].tests[]] | all(.status == "PASSED")) and
    ([.report.criteria[].tests[].test] | sort) == ($tests | sort)
' --arg candidate "$candidate" --argjson tests "$expected_tests"

request 409 operator POST "$path/decisions" "$(review "$base_sha")" >/dev/null
done_run=$(request 200 operator POST "$path/decisions" "$(review "$candidate")")
assert_json "$done_run" '.status == "SIMULATION_COMPLETE" and .reviewApprovedRevision == 1'

stop_server
start_server
stored=$(request 200 operator GET "$path/evidence")
assert_json "$stored" '
    .contract.pilotCandidate.baseCommit == $base and .contract.pilotCandidate.direction == "ASC" and
    .contract.commit == $candidate and .report.commit == $candidate and .report.passed == true
' --arg candidate "$candidate" --arg base "$base_sha"
audit=$(request 200 operator GET "$path/decisions")
assert_json "$audit" '
    length == 2 and last.decision == "APPROVE_REVIEW" and last.commit == $candidate and last.revision == 1
' --arg candidate "$candidate"

plan=$(request 200 operator GET "$path/draft-pr")
assert_json "$plan" '
    .runId == $run and .revision == 1 and .repository == "afr0k1/ai-sdlc" and .base == "main" and
    .baseCommit == $base and .candidateCommit == $candidate and .branch == ("devflow/pilot/" + $run + "/" + $candidate)
' --arg run "$run_id" --arg base "$base_sha" --arg candidate "$candidate"
request 409 operator POST "$path/draft-pr" "$(jq -cn --arg commit "$base_sha" '{revision:1,commit:$commit}')" >/dev/null
request 401 ci POST "$path/draft-pr" "$publish_body" >/dev/null
request 503 operator POST "$path/draft-pr" "$publish_body" >/dev/null

printf 'Pilot candidate server smoke passed: immutable binding, three trusted tests, exact candidate approval and durable metadata.\n'

# Every route uses the candidate produced for that route, not a baseline or a borrowed test report.
backend_candidate=$candidate
frontend_candidate=$(cat "$frontend_artifacts/commit.txt")
joint_candidate=$(cat "$fullstack_artifacts/commit.txt")
[[ $frontend_candidate =~ $sha_pattern && $joint_candidate =~ $sha_pattern &&
   $frontend_candidate != "$base_sha" && $joint_candidate != "$base_sha" &&
   $frontend_candidate != "$backend_candidate" && $joint_candidate != "$backend_candidate" &&
   $frontend_candidate != "$joint_candidate" &&
   $(cat "$frontend_artifacts/base-commit.txt") == "$base_sha" &&
   $(cat "$fullstack_artifacts/base-commit.txt") == "$base_sha" &&
   $(cat "$fullstack_artifacts/backend-commit.txt") == "$joint_candidate" &&
   $(cat "$fullstack_artifacts/frontend-commit.txt") == "$joint_candidate" ]]
[[ -s $frontend_artifacts/frontend-junit.xml && -s $fullstack_artifacts/frontend-junit.xml &&
   -s $fullstack_artifacts/TEST-junit-jupiter.xml ]]

for route in view stack; do
    process="pilot-order-$route-smoke-$(date +%s)-$BASHPID-$RANDOM"
    scope=FRONTEND
    count=6
    direction=null
    candidate=$frontend_candidate
    frontend_report="$frontend_artifacts/frontend-junit.xml"
    frontend_sha=$frontend_candidate
    if [[ $route == stack ]]; then
        scope=FULLSTACK
        count=9
        direction='"ASC"'
        candidate=$joint_candidate
        frontend_report="$fullstack_artifacts/frontend-junit.xml"
        frontend_sha=$(cat "$fullstack_artifacts/frontend-commit.txt")
        report="$fullstack_artifacts/TEST-junit-jupiter.xml"
    fi
    template=$(jq -cn --arg process "$process" \
        '{process:$process,version:1,steps:["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","CI","REVIEW"]}')
    request 201 operator POST /api/templates "$template" >/dev/null
    run=$(request 201 operator POST /api/runs "$(jq -cn --arg process "$process" \
        '{process:$process,request:"Apply the selected order fixture changes"}')")
    run_id=$(jq -er .id <<<"$run")
    path="/api/runs/$run_id"
    binding=$(candidate_body "$candidate" | jq --argjson direction "$direction" \
        '.direction = $direction | .frontendRole = "STATUS"')
    request 409 operator POST "$path/pilot-candidate" "$binding" >/dev/null
    request 200 operator POST "$path/decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
    wait_for_job "$run_id" 1
    request 409 operator POST "$path/evidence-contract" "$different_contract" >/dev/null
    request 400 operator POST "$path/pilot-candidate" "$(jq 'del(.frontendRole)' <<<"$binding")" >/dev/null
    registered=$(request 200 operator POST "$path/pilot-candidate" "$binding")
    assert_json "$registered" '.contract.pilotCandidate.scope == $scope and .contract.pilotCandidate.frontendRole == "STATUS"
        and (.contract.criteria | length == $count)' --arg scope "$scope" --argjson count "$count"
    request 200 operator POST "$path/pilot-candidate" "$binding" >/dev/null
    request 409 operator POST "$path/pilot-candidate" "$(jq '.frontendRole = "ALERT"' <<<"$binding")" >/dev/null

    jq -cn --arg runId "$run_id" --arg commit "$candidate" --arg frontendCommit "$frontend_sha" \
        --rawfile frontendJunitXml "$frontend_report" \
        '{runId:$runId,revision:1,commit:$commit,frontendCommit:$frontendCommit,frontendJunitXml:$frontendJunitXml}' >"$work/scoped.json"
    if [[ $route == stack ]]; then
        request 400 ci POST /api/ci/evidence "@$work/scoped.json" >/dev/null
        make_submission "$candidate"
        request 400 ci POST /api/ci/evidence "@$work/submission.json" >/dev/null
        jq --rawfile be "$report" '.junitXml = $be' "$work/scoped.json" >"$work/fullstack.json"
        mv "$work/fullstack.json" "$work/scoped.json"
    fi
    jq --arg sha "$base_sha" '.frontendCommit = $sha' "$work/scoped.json" >"$work/wrong.json"
    request 409 ci POST /api/ci/evidence "@$work/wrong.json" >/dev/null
    jq '.revision = 2' "$work/scoped.json" >"$work/wrong.json"
    request 409 ci POST /api/ci/evidence "@$work/wrong.json" >/dev/null
    jq --rawfile be "$report" '.frontendJunitXml = $be' "$work/scoped.json" >"$work/wrong.json"
    request 400 ci POST /api/ci/evidence "@$work/wrong.json" >/dev/null
    request 409 operator POST "$path/decisions" "$(review "$candidate")" >/dev/null
    evidence=$(request 200 ci POST /api/ci/evidence "@$work/scoped.json")
    assert_json "$evidence" '.report.passed == true and .report.commit == $sha and
        (.report.criteria | length == $count and all(.passed))' --arg sha "$candidate" --argjson count "$count"
    request 200 ci POST /api/ci/evidence "@$work/scoped.json" >/dev/null
    request 409 operator GET "$path/draft-pr" >/dev/null
    request 200 operator POST "$path/decisions" "$(review "$candidate")" >/dev/null
    plan=$(request 200 operator GET "$path/draft-pr")
    assert_json "$plan" '.scope == $scope and .runId == $run and .revision == 1
        and .repository == "afr0k1/ai-sdlc" and .baseCommit == $base and .candidateCommit == $sha
        and .branch == ("devflow/pilot/" + $run + "/" + $sha)' \
        --arg scope "$scope" --arg run "$run_id" --arg base "$base_sha" --arg sha "$candidate"
    publication=$(jq -cn --arg commit "$candidate" '{revision:1,commit:$commit}')
    request 401 ci POST "$path/draft-pr" "$publication" >/dev/null
    request 503 operator POST "$path/draft-pr" "$publication" >/dev/null
done

stop_server
start_server
stored=$(request 200 operator GET "$path/evidence")
assert_json "$stored" '.contract.pilotCandidate.scope == "FULLSTACK" and .contract.pilotCandidate.frontendRole == "STATUS"
    and .report.passed == true and (.report.criteria | length == 9 and all(.passed))'
printf 'Scoped pilot smoke passed: real Java and Node reports on a two-file candidate, exact SHA, and fail-closed review.\n'

if [[ -n ${DEVFLOW_SMOKE_MODEL_URL:-} ]]; then
    # Exercise the actual operator command from a persisted manual approval.
    process="pilot-order-stack-command-$(date +%s)-$BASHPID-$RANDOM"
    template=$(jq -cn --arg process "$process" \
        '{process:$process,version:1,steps:["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","CI","REVIEW"]}')
    request 201 operator POST /api/templates "$template" >/dev/null
    rule=$(request 201 operator POST /api/project-memory \
        '{"guidance":"Retain agreed developer convention","source":"PILOT_AUDIT_SOURCE_NEVER_IN_PROMPT","enabled":true}')
    rule_id=$(jq -er .id <<<"$rule")
    run=$(request 201 operator POST /api/runs "$(jq -cn --arg process "$process" \
        '{process:$process,request:"Sort orders by ascending ID and announce empty results with a polite status",requirementsDraftRequired:true}')")
    run_id=$(jq -er .id <<<"$run")
    path="/api/runs/$run_id"
    exercise_command() {
        DEVFLOW_URL="$base" DEVFLOW_MODEL_BASE_URL="$DEVFLOW_SMOKE_MODEL_URL" DEVFLOW_MODEL_PROVIDER=openai-compatible \
            DEVFLOW_MODEL_CHAT_MODEL=test-chat DEVFLOW_MODEL_EMBEDDING_MODEL=test-embed DEVFLOW_MODEL_API_KEY=fixture-key \
            bash "$root/scripts/run-verified-pilot.sh" "$run_id" 1 "$work/operator-candidate"
    }
    refused=0
    exercise_command || refused=$?
    [[ $refused == 2 && ! -e $work/operator-candidate ]]
    draft=$(request 200 operator POST "$path/requirements-draft" '{"revision":1}')
    assert_json "$draft" '.revision == 1 and (.spec.criteria | length == 2) and .spec.questions == []
        and ([.spec.criteria[].sourceIds[]] | all(. == "request"))'
    request 200 operator POST "$path/decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
    wait_for_job "$run_id" 1
    request 200 operator POST "/api/project-memory/$rule_id" \
        '{"version":1,"guidance":"Do not send this newer convention","source":"A later decision","enabled":true}' >/dev/null
    exercise_command
    expected_commit=$(cat "$work/operator-candidate/commit.txt")
    [[ $expected_commit =~ $sha_pattern && $expected_commit != "$base_sha" ]]
    result=$(request 200 operator GET "$path/evidence")
    assert_json "$result" '.contract.pilotCandidate.scope == "FULLSTACK" and .contract.pilotCandidate.frontendRole == "STATUS"
        and .contract.commit == $sha and .report.commit == $sha and .report.passed == true
        and (.report.criteria | length == 9 and all(.passed))' --arg sha "$expected_commit"
    awaiting_review=$(request 200 operator GET "$path")
    assert_json "$awaiting_review" '.status == "WAITING_REVIEW" and .reviewApprovedRevision == null'
    request 200 operator POST "$path/decisions" "$(review "$expected_commit")" >/dev/null
    printf 'Verified operator command smoke passed: reads approved scope, binds exact evidence, and never approves review.\n'
fi

if [[ -n $failed_artifacts ]]; then
    candidate=$(cat "$failed_artifacts/commit.txt")
    [[ $candidate =~ $sha_pattern && $candidate != "$base_sha" && $candidate != "$joint_candidate" &&
       $(cat "$failed_artifacts/base-commit.txt") == "$base_sha" &&
       $(cat "$failed_artifacts/backend-commit.txt") == "$candidate" &&
       $(cat "$failed_artifacts/frontend-commit.txt") == "$candidate" ]]
    process="pilot-order-stack-repair-$(date +%s)-$BASHPID-$RANDOM"
    template=$(jq -cn --arg process "$process" \
        '{process:$process,version:1,steps:["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","CI","REVIEW"]}')
    request 201 operator POST /api/templates "$template" >/dev/null
    run=$(request 201 operator POST /api/runs "$(jq -cn --arg process "$process" \
        '{process:$process,request:"Use ascending order and polite announcements"}')")
    run_id=$(jq -er .id <<<"$run")
    path="/api/runs/$run_id"
    request 200 operator POST "$path/decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
    wait_for_job "$run_id" 1
    request 204 operator GET "$path/repair-suggestion" >/dev/null
    binding=$(candidate_body "$candidate" | jq '.direction = "DESC" | .frontendRole = "ALERT"')
    request 200 operator POST "$path/pilot-candidate" "$binding" >/dev/null
    request 204 operator GET "$path/repair-suggestion" >/dev/null
    jq -cn --arg runId "$run_id" --arg commit "$candidate" \
        --rawfile junitXml "$failed_artifacts/TEST-junit-jupiter.xml" \
        --rawfile frontendJunitXml "$failed_artifacts/frontend-junit.xml" \
        '{runId:$runId,revision:1,commit:$commit,junitXml:$junitXml,
          frontendCommit:$commit,frontendJunitXml:$frontendJunitXml}' >"$work/repair-submission.json"
    failure=$(request 200 ci POST /api/ci/evidence "@$work/repair-submission.json")
    assert_json "$failure" '.report.passed == false and ([.report.criteria[] | select(.passed == false) | .id]
        == ["AC-3","AC-7","AC-8"])'
    request 401 ci GET "$path/repair-suggestion" >/dev/null
    suggestion=$(request 200 operator GET "$path/repair-suggestion")
    assert_json "$suggestion" '.revision == 1 and .candidateCommit == $sha and .scope == "FULLSTACK"
        and .reason == "REVIEWED_CORRECTION_AVAILABLE" and .originalDirection == "DESC" and .originalFrontendRole == "ALERT"
        and .suggestion == {direction:"ASC",frontendRole:"STATUS",criterionIds:["AC-3","AC-7","AC-8"]}' --arg sha "$candidate"
    request 409 operator POST "$path/decisions" "$(review "$candidate")" >/dev/null
    request 409 operator GET "$path/draft-pr" >/dev/null
    if [[ ${DEVFLOW_VERIFY_REPAIR_UI:-false} == true ]]; then
        DEVFLOW_UI_URL="$base" DEVFLOW_REPAIR_UI_RUN_ID="$run_id" node "$root/scripts/smoke-repair-ui.cjs"
    fi
    revised=$(request 200 operator POST "$path/revisions" '{"revision":1,"request":"Keep ascending sort and polite status"}')
    assert_json "$revised" '.revision == 2 and .status == "WAITING_REQUIREMENTS"'
    request 204 operator GET "$path/repair-suggestion" >/dev/null
    request 204 operator GET "$path/repair-comparison?fromRevision=1" >/dev/null
    request 200 operator POST "$path/decisions" '{"revision":2,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
    wait_for_job "$run_id" 2
    corrected=$(candidate_body "$joint_candidate" | jq '.revision = 2 | .frontendRole = "STATUS"')
    request 200 operator POST "$path/pilot-candidate" "$corrected" >/dev/null
    jq -cn --arg runId "$run_id" --arg commit "$joint_candidate" \
        --rawfile junitXml "$fullstack_artifacts/TEST-junit-jupiter.xml" \
        --rawfile frontendJunitXml "$fullstack_artifacts/frontend-junit.xml" \
        '{runId:$runId,revision:2,commit:$commit,junitXml:$junitXml,
          frontendCommit:$commit,frontendJunitXml:$frontendJunitXml}' >"$work/repair-corrected.json"
    repaired=$(request 200 ci POST /api/ci/evidence "@$work/repair-corrected.json")
    assert_json "$repaired" '.report.passed == true and (.report.criteria | length == 9)'
    proof=$(request 200 operator GET "$path/repair-comparison?fromRevision=1")
    assert_json "$proof" '.runId == $run and .beforeRevision == 1 and .afterRevision == 2 and
        .beforeCommit == $bad and .afterCommit == $good and .beforePassedCount == 6 and
        .afterPassedCount == 9 and .fixedCriterionIds == ["AC-3","AC-7","AC-8"]' \
        --arg run "$run_id" --arg bad "$candidate" --arg good "$joint_candidate"
    request 204 operator GET "$path/repair-comparison?fromRevision=2" >/dev/null
    if [[ ${DEVFLOW_VERIFY_REPAIR_UI:-false} == true ]]; then
        DEVFLOW_UI_URL="$base" DEVFLOW_COMPARISON_UI_RUN_ID="$run_id" node "$root/scripts/smoke-comparison-ui.cjs"
    fi
    request 409 operator GET "$path/draft-pr" >/dev/null
    printf 'Repair suggestion smoke passed: exact failed Java and Node criteria, no implicit approval, and 6/9 to 9/9 on the corrected revision.\n'
fi
