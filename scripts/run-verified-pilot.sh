#!/usr/bin/env bash
# Produce evidence for an already-approved local pilot; never approve, push or publish.
set -Eeuo pipefail

fail() { printf '%s\n' "$*" >&2; exit 2; }
trap 'fail "Verified pilot stopped at line $LINENO."' ERR
sha_pattern='^([0-9a-f]{40}|[0-9a-f]{64})$'
uuid_pattern='^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
token_pattern='^[A-Za-z0-9_-]{32,128}$'
[[ $# == 3 && $1 =~ $uuid_pattern && $2 =~ ^[1-9][0-9]{0,9}$ ]] ||
    fail "Usage: $0 RUN_UUID REVISION NEW_OUTPUT_DIR"
id=$1 revision=$2 output=$3
(( revision <= 2147483647 )) || fail 'Revision exceeds the supported range.'
[[ -n $output && ! -e $output && ! -L $output && -d $(dirname -- "$output") ]] ||
    fail 'Choose a new output directory under an existing directory.'

require_loopback() {
    local value=$1 label=$2 port
    [[ $value =~ ^http://(127\.0\.0\.1|\[::1\]):([1-9][0-9]{0,4})$ ]] ||
        fail "$label must be an explicit HTTP numeric loopback origin with a port."
    port=${BASH_REMATCH[2]}
    (( port <= 65535 )) || fail "$label port is outside the TCP port range."
}
require_loopback "${DEVFLOW_URL:-}" DEVFLOW_URL
operator=${DEVFLOW_API_TOKEN:-} ci=${DEVFLOW_CI_TOKEN:-}
[[ $operator =~ $token_pattern && $ci =~ $token_pattern && $operator != "$ci" ]] ||
    fail 'Set distinct valid DEVFLOW_API_TOKEN and DEVFLOW_CI_TOKEN values.'
for tool in java git curl jq python3 timeout; do
    command -v "$tool" >/dev/null || fail "Missing $tool."
done

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
jar="$root/build/libs/devflow-0.1.0-SNAPSHOT.jar"
backend_target=examples/order-filter/src/OrderFilter.java
frontend_target=examples/order-view/src/order-view.mjs
without_credentials() {
    env -i "PATH=$PATH" "HOME=$HOME" "TMPDIR=${TMPDIR:-/tmp}" "LANG=C.UTF-8" "$@"
}
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
api() {
    local expected=$1 auth=$2 method=$3 path=$4 payload=${5:-} status
    local -a opts=(--silent --show-error --noproxy '*' --max-time 20 --request "$method"
        --output "$work/response.json" --write-out '%{http_code}')
    if [[ -n $payload ]]; then
        opts+=(--header 'Content-Type: application/json' --data-binary "@$payload")
    fi
    # Ignore ~/.curlrc; never put bearer or request body in curl argv.
    status=$(printf 'header = "Authorization: Bearer %s"\n' "$auth" |
        without_credentials curl -q --config - "${opts[@]}" "$DEVFLOW_URL$path") ||
        fail "Local API request failed: $method $path."
    [[ $status == "$expected" ]] || fail "$method $path: expected HTTP $expected, got $status."
}
require_active() {
    api 200 "$operator" GET "/api/runs/$id"
    jq -e --arg id "$id" --argjson rev "$revision" '
        .id == $id and .revision == $rev and .requirementsApprovedRevision == $rev
        and .status == "WAITING_REVIEW" and .evidenceRequired == true
        and (.request | type == "string" and length > 0 and length <= 25000 and (contains("\u0000") | not))
    ' "$work/response.json" >/dev/null ||
        fail 'Run must be waiting for review with CI evidence enabled and requirements approved at this revision.'
}

require_active
process=$(jq -er '.process' "$work/response.json")
if jq -e '.requirementsDraftRequired == true' "$work/response.json" >/dev/null; then
    api 200 "$operator" GET "/api/runs/$id/requirements-draft"
    jq -e --arg id "$id" --argjson rev "$revision" '
        .runId == $id and .revision == $rev and .spec.questions == []
        and (.spec.goal | type == "string" and length > 0 and (contains("\u0000") | not))
        and (.spec.criteria | type == "array" and length > 0
            and all((.id | type == "string" and test("^AC-[1-9][0-9]*$"))
                and (.text | type == "string" and length > 0 and (contains("\u0000") | not))))
    ' "$work/response.json" >/dev/null || fail 'The approved requirements draft does not match the run revision.'
    task=$(jq -er '
        "[APPROVED_REQUIREMENTS]\nGoal: " + .spec.goal + "\n"
        + (.spec.criteria | map(.id + ": " + .text) | join("\n"))
    ' "$work/response.json")
else
    # Sentinel preserves trailing newlines through Bash command substitution.
    task=$(jq -erj '.request + "."' "$work/response.json")
    task=${task%.}
fi
api 200 "$operator" GET "/api/runs/$id/project-memory?revision=$revision"
guidance=$(jq -ce '
    select(type == "array" and length <= 6)
    | map(.guidance | select(type == "string" and length > 0 and length <= 240
        and (contains("\u0000") | not)))
' "$work/response.json")
[[ $(jq '. | length' "$work/response.json") == "$(jq 'length' <<<"$guidance")" ]] ||
    fail 'The server returned invalid project guidance.'
if [[ $guidance != '[]' ]]; then
    task+=$'\n[APPROVED_PROJECT_GUIDANCE]\n'
    task+="$guidance"
fi
(( ${#task} <= 4000 )) || fail 'Shorten the approved requirements or project rules: the pilot accepts up to 4000 characters combined.'
case "$process" in
    pilot-order-filter|pilot-order-filter-*) scope=BACKEND; count=3 ;;
    pilot-order-view|pilot-order-view-*) scope=FRONTEND; count=6 ;;
    pilot-order-stack|pilot-order-stack-*) scope=FULLSTACK; count=9 ;;
    *) fail 'Run does not use a fixed verified pilot template.' ;;
esac
api 204 "$operator" GET "/api/runs/$id/evidence"
[[ -f $jar ]] || fail 'Build the packaged server with ./gradlew bootJar first.'
extension_jar=${DEVFLOW_EXTENSION_JAR:-}
if [[ -n $extension_jar ]]; then
    [[ $extension_jar == /*.jar && -f $extension_jar && ! -L $extension_jar &&
       $extension_jar != *[,!]* && $extension_jar != *$'\n'* && $extension_jar != *$'\r'* ]] ||
        fail 'DEVFLOW_EXTENSION_JAR must be the absolute path of one trusted local JAR.'
fi
base=$(without_credentials git -C "$root" rev-parse --verify HEAD)
[[ $base =~ $sha_pattern ]] || fail 'Could not determine the exact checkout commit.'
propose() {
    local cli=$1 target=$2 stem=$3 entry
    entry=$(without_credentials git -C "$root" ls-tree "$base" -- "$target")
    [[ $entry == '100644 blob '* ]] || fail "Expected a fixed regular source blob: $target."
    without_credentials git -C "$root" show "$base:$target" >"$work/$stem.source"
    # The model process receives only dedicated model configuration, never the CI/operator tokens.
    # Transfer the key via stdin to the clean child shell, not via a process argument.
    printf '%s\0' "${DEVFLOW_MODEL_API_KEY:-}" |
        without_credentials env "DEVFLOW_MODEL_PROVIDER=${DEVFLOW_MODEL_PROVIDER:-}" \
        "DEVFLOW_MODEL_BASE_URL=${DEVFLOW_MODEL_BASE_URL:-}" \
        "DEVFLOW_MODEL_CHAT_MODEL=${DEVFLOW_MODEL_CHAT_MODEL:-}" \
        "DEVFLOW_MODEL_EMBEDDING_MODEL=${DEVFLOW_MODEL_EMBEDDING_MODEL:-}" \
        "DEVFLOW_EXTENSION_JAR=$extension_jar" \
        bash -c '
            IFS= read -r -d "" DEVFLOW_MODEL_API_KEY || exit 2
            export DEVFLOW_MODEL_API_KEY
            cd "$1"; shift
            if [[ -n $DEVFLOW_EXTENSION_JAR ]]; then
                app=$1; shift
                exec timeout --kill-after=5s 45s java "-Dloader.path=$DEVFLOW_EXTENSION_JAR" \
                    -cp "$app" org.springframework.boot.loader.launch.PropertiesLauncher "$@"
            fi
            exec timeout --kill-after=5s 45s java -jar "$@"
        ' bash "$root" "$jar" "$cli" "--base-commit=$base" "--source=$work/$stem.source" "--task=$task" \
        "--out=$work/$stem.json"
}
direction=null role=null
if [[ $scope != FRONTEND ]]; then
    propose --pilot-propose "$backend_target" backend
    direction=$(jq -ce --arg sha "$base" 'select(.baseCommit == $sha) | .direction | select(. == "ASC" or . == "DESC")' "$work/backend.json")
fi
if [[ $scope != BACKEND ]]; then
    propose --frontend-pilot-propose "$frontend_target" frontend
    role=$(jq -ce --arg sha "$base" 'select(.baseCommit == $sha) | .role | select(. == "STATUS" or . == "ALERT")' "$work/frontend.json")
fi
case "$scope" in
    BACKEND) runner=(test-pilot-proposal.sh "$base" "$work/backend.json") ;;
    FRONTEND) runner=(test-frontend-pilot-proposal.sh "$base" "$work/frontend.json") ;;
    FULLSTACK) runner=(test-pilot-proposal.sh --fullstack "$base" "$work/backend.json" "$work/frontend.json") ;;
esac
if without_credentials bash "$root/scripts/${runner[0]}" "${runner[@]:1}" "$output"; then
    runner_result=0
else
    runner_result=$?
    [[ $runner_result == 1 ]] || fail 'The isolated test runner did not produce completed results.'
fi
candidate=$(cat "$output/commit.txt")
[[ $candidate =~ $sha_pattern && $candidate != "$base" && $(cat "$output/base-commit.txt") == "$base" ]] ||
    fail 'Test artifacts did not identify one new commit on the exact proposal base.'
reports=()
report_args=()
if [[ $scope != FRONTEND ]]; then
    reports+=("$output/TEST-junit-jupiter.xml")
    report_args+=(--rawfile junitXml "${reports[-1]}")
fi
if [[ $scope != BACKEND ]]; then
    reports+=("$output/frontend-junit.xml")
    report_args+=(--rawfile frontendJunitXml "${reports[-1]}" --arg frontendCommit "$candidate")
fi
if [[ $scope == FULLSTACK ]]; then
    [[ $(cat "$output/backend-commit.txt") == "$candidate" &&
       $(cat "$output/frontend-commit.txt") == "$candidate" ]] ||
        fail 'Both test lanes must identify the same fullstack candidate.'
fi
# Check completion and size before binding; the server still checks trusted test identities.
without_credentials python3 - "${reports[@]}" <<'PY'
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

for name in sys.argv[1:]:
    with Path(name).open("rb") as source:
        report = source.read(1_000_001)
    if not report or len(report) > 1_000_000 or b"<!DOCTYPE" in report or b"\0" in report:
        raise SystemExit("Missing or unusable JUnit XML")
    root = ET.fromstring(report.decode("utf-8"))
    if root.tag not in ("testsuite", "testsuites") or next(root.iter("testcase"), None) is None:
        raise SystemExit("The test runner did not return a completed JUnit report")
PY

require_active
jq -cn --argjson revision "$revision" --arg baseCommit "$base" --arg candidateCommit "$candidate" \
    --argjson direction "$direction" --argjson frontendRole "$role" \
    '{revision:$revision,baseCommit:$baseCommit,candidateCommit:$candidateCommit,direction:$direction,frontendRole:$frontendRole}' \
    >"$work/binding.json"
api 200 "$operator" POST "/api/runs/$id/pilot-candidate" "$work/binding.json"
jq -e --arg id "$id" --argjson rev "$revision" --arg commit "$candidate" --arg base "$base" --arg scope "$scope" \
    --argjson direction "$direction" --argjson role "$role" --argjson count "$count" '
    .contract | .runId == $id and .revision == $rev and .commit == $commit
    and (.criteria | length == $count)
    and .pilotCandidate.baseCommit == $base and .pilotCandidate.scope == $scope
    and .pilotCandidate.direction == $direction and .pilotCandidate.frontendRole == $role
' "$work/response.json" >/dev/null || fail 'Server returned a different pilot contract.'
jq -cn --arg runId "$id" --argjson revision "$revision" --arg commit "$candidate" "${report_args[@]}" \
    '$ARGS.named' >"$work/submission.json"
api 200 "$ci" POST /api/ci/evidence "$work/submission.json"
jq -e --arg id "$id" --argjson rev "$revision" --arg commit "$candidate" --argjson count "$count" '
    .report | .runId == $id and .revision == $rev and .commit == $commit and .origin == "CI_TOKEN"
    and (.criteria | length == $count) and (.passed | type == "boolean")
' "$work/response.json" >/dev/null || fail 'Server returned a different or incomplete evidence report.'
jq '.report' "$work/response.json"
if jq -e '.report.passed == true' "$work/response.json" >/dev/null; then
    [[ $runner_result == 0 ]] || fail 'Server accepted evidence from a locally failed test run.'
    exit 0
fi
exit 3
