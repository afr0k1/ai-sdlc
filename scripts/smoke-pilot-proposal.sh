#!/usr/bin/env bash
# Exercises the real Spring AI adapter with a local model API protocol fixture.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
jar="$root/build/libs/devflow-0.1.0-SNAPSHOT.jar"
base=$(git -C "$root" rev-parse --verify HEAD)
tmp=$(mktemp -d)
pid=
cleanup() {
    if [[ -n $pid ]]; then
        kill "$pid" 2>/dev/null || true
        wait "$pid" 2>/dev/null || true
    fi
    rm -rf -- "$tmp"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
without_credentials() {
    env -u DEVFLOW_GITHUB_TOKEN -u DEVFLOW_API_TOKEN -u DEVFLOW_CI_TOKEN -u DEVFLOW_DB_URL -u DEVFLOW_DB_USER -u DEVFLOW_DB_PASSWORD "$@"
}
git -C "$root" show "$base:examples/order-filter/src/OrderFilter.java" >"$tmp/source.java"
cat >"$tmp/model.py" <<'PY'
import json
import pathlib
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer

class Handler(BaseHTTPRequestHandler):
    def read_payload(self):
        cap = 65_536
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            data = bytearray()
            while True:
                line = self.rfile.readline(128)
                if not line.endswith(b"\r\n"):
                    raise ValueError("Invalid chunk header")
                length = int(line.split(b";", 1)[0], 16)
                if length < 0 or len(data) + length > cap:
                    raise ValueError("Request too large")
                if length == 0:
                    while True:
                        trailer = self.rfile.readline(4096)
                        if trailer == b"\r\n":
                            return bytes(data)
                        if not trailer.endswith(b"\r\n"):
                            raise ValueError("Invalid chunk trailer")
                chunk = self.rfile.read(length)
                if len(chunk) != length or self.rfile.read(2) != b"\r\n":
                    raise ValueError("Invalid chunk data")
                data.extend(chunk)
        length = int(self.headers.get("Content-Length", "0"))
        if length < 1 or length > cap:
            raise ValueError("Invalid request length")
        return self.rfile.read(length)

    def do_POST(self):
        if self.path not in ("/v1/chat/completions", "/v1/embeddings"):
            self.send_error(404)
            return
        self.connection.settimeout(5)
        try:
            query = json.loads(self.read_payload())
        except (ValueError, OSError):
            self.send_error(400)
            return
        if self.path == "/v1/embeddings":
            inputs = query["input"]
            if isinstance(inputs, str):
                inputs = [inputs]
            result = {"data": [{"index": i, "embedding": [1.0, 0.0]} for i, _ in enumerate(inputs)]}
        else:
            pathlib.Path(sys.argv[2]).write_text(json.dumps(query, ensure_ascii=False), encoding="utf-8")
            messages = str(query.get("messages", []))
            if "Ты бизнес-аналитик" in messages:
                choice = {"goal": "Update order list behavior",
                          "criteria": [
                              {"text": "Sort orders by ascending ID", "sourceIds": ["request"]},
                              {"text": "Announce empty results with a polite status", "sourceIds": ["request"]}
                          ], "questions": []}
            else:
                frontend = "OrderView" in messages
                if "[APPROVED_REQUIREMENTS]" in messages:
                    if ("PILOT_AUDIT_SOURCE_NEVER_IN_PROMPT" in messages or
                            "Do not send this newer convention" in messages or not all(
                                fragment in messages for fragment in
                                ("Update order list behavior", "AC-1: Sort orders by ascending ID",
                                 "AC-2: Announce empty results with a polite status",
                                 "[APPROVED_PROJECT_GUIDANCE]", "Retain agreed developer convention"))):
                        self.send_error(400)
                        return
                    with pathlib.Path(sys.argv[2]).with_name("approved-lanes.txt").open("a") as calls:
                        calls.write("FRONTEND\n" if frontend else "BACKEND\n")
                choice = {"role": "STATUS"} if frontend else {"direction": "ASC"}
            result = {
                "choices": [{"message": {"role": "assistant", "content": json.dumps(choice)}}],
            }
        response = json.dumps(result).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(response)))
        self.end_headers()
        self.wfile.write(response)

server = HTTPServer(("127.0.0.1", 0), Handler)
pathlib.Path(sys.argv[1]).write_text(str(server.server_port), encoding="utf-8")
server.serve_forever()
PY
env -u DEVFLOW_GITHUB_TOKEN -u DEVFLOW_API_TOKEN -u DEVFLOW_CI_TOKEN -u DEVFLOW_DB_URL -u DEVFLOW_DB_USER -u DEVFLOW_DB_PASSWORD \
    python3 "$tmp/model.py" "$tmp/port" "$tmp/model-request.json" >"$tmp/model.log" 2>&1 &
pid=$!
for ((i=0;i<50;i++)); do
    if [[ -s $tmp/port ]]; then break; fi
    kill -0 "$pid"
    sleep 0.1
done
[[ -s $tmp/port ]]
export DEVFLOW_MODEL_PROVIDER=openai-compatible DEVFLOW_MODEL_API_KEY=fixture-key
export DEVFLOW_MODEL_CHAT_MODEL=test-chat DEVFLOW_MODEL_EMBEDDING_MODEL=test-embed
export DEVFLOW_MODEL_BASE_URL="http://127.0.0.1:$(cat "$tmp/port")/v1"
printf 'Requesting proposal from local model API fixture...\n'
if ! without_credentials env "DEVFLOW_MODEL_BASE_URL=$DEVFLOW_MODEL_BASE_URL" \
    DEVFLOW_MODEL_PROVIDER=openai-compatible DEVFLOW_MODEL_API_KEY=fixture-key \
    DEVFLOW_MODEL_CHAT_MODEL=test-chat DEVFLOW_MODEL_EMBEDDING_MODEL=test-embed timeout --kill-after=5s 45s java -jar "$jar" --pilot-propose "--base-commit=$base" "--source=$tmp/source.java" \
    "--task=Ascending order ID; preserve ownership and status filtering" \
    "--out=$tmp/proposal.json"; then
    if [[ -s $tmp/proposal.json ]]; then
        printf 'The proposal was written but its process did not exit successfully.\n' >&2
    fi
    cat "$tmp/model.log" >&2
    exit 1
fi
jq -e '
    ((.tools // []) | length == 0) and
    ([.messages[].content] | tostring | contains("Ascending order ID") and contains("OrderFilter"))
' "$tmp/model-request.json" >/dev/null
jq -e --arg sha "$base" '.baseCommit == $sha and .direction == "ASC"' "$tmp/proposal.json" >/dev/null

printf 'Testing the ascending candidate...\n'
without_credentials bash "$root/scripts/test-pilot-proposal.sh" "$base" "$tmp/proposal.json" "$tmp/pass"
[[ $(cat "$tmp/pass/commit.txt") != "$base" && $(cat "$tmp/pass/base-commit.txt") == "$base" ]]
grep -q -F '.sorted(java.util.Comparator.comparing(Order::id))' "$tmp/pass/proposal.diff"

# A different but structurally valid choice must fail the fixed, independent sorting contract.
jq '.direction = "DESC"' "$tmp/proposal.json" >"$tmp/descending.json"
printf 'Testing that the descending candidate is rejected...\n'
rc=0
without_credentials bash "$root/scripts/test-pilot-proposal.sh" "$base" "$tmp/descending.json" "$tmp/fail" || rc=$?
[[ $rc == 1 ]]

python3 - "$tmp/pass/TEST-junit-jupiter.xml" "$tmp/fail/TEST-junit-jupiter.xml" <<'PY'
import sys
import xml.etree.ElementTree as ET

for filename, sorting_should_fail in zip(sys.argv[1:], (False, True)):
    cases = {case.get("name"): case for case in ET.parse(filename).getroot().iter("testcase")}
    assert len(cases) == 3, cases
    assert "filtersByOwnerAndStatus()" in cases and "clearingStatusStillLimitsToOwner()" in cases, cases
    failed = {name for name, case in cases.items() if case.find("failure") is not None or case.find("error") is not None}
    assert failed == ({"sortsFilteredOrdersById()"} if sorting_should_fail else set()), failed
PY
printf 'Proposal smoke passed: structured model API response, exact candidate commit, and independent ASC/DESC verification.\n'

if [[ ${DEVFLOW_VERIFY_FRONTEND_PROPOSAL:-false} == true || ${DEVFLOW_VERIFY_CANDIDATE_SERVER:-false} == true ]]; then
    git -C "$root" show "$base:examples/order-view/src/order-view.mjs" >"$tmp/source.mjs"
    printf 'Requesting frontend proposal from the local model API fixture...\n'
    without_credentials env "DEVFLOW_MODEL_BASE_URL=$DEVFLOW_MODEL_BASE_URL" \
    DEVFLOW_MODEL_PROVIDER=openai-compatible DEVFLOW_MODEL_API_KEY=fixture-key \
    DEVFLOW_MODEL_CHAT_MODEL=test-chat DEVFLOW_MODEL_EMBEDDING_MODEL=test-embed timeout --kill-after=5s 45s java -jar "$jar" \
        --frontend-pilot-propose "--base-commit=$base" "--source=$tmp/source.mjs" \
        "--task=Announce empty order results as a polite status without interrupting" \
        "--out=$tmp/frontend-proposal.json"
    jq -e '((.tools // []) | length == 0) and
        ([.messages[].content] | tostring | contains("polite status") and contains("OrderView"))' \
        "$tmp/model-request.json" >/dev/null
    jq -e --arg sha "$base" '.baseCommit == $sha and .role == "STATUS"' "$tmp/frontend-proposal.json" >/dev/null

    without_credentials bash "$root/scripts/test-frontend-pilot-proposal.sh" "$base" "$tmp/frontend-proposal.json" "$tmp/frontend-pass"
    [[ $(cat "$tmp/frontend-pass/commit.txt") != "$base" && $(cat "$tmp/frontend-pass/base-commit.txt") == "$base" ]]
    grep -q -F 'message.setAttribute("role", "status");' "$tmp/frontend-pass/proposal.diff"

    jq '.role = "ALERT"' "$tmp/frontend-proposal.json" >"$tmp/frontend-alert.json"
    rc=0
    without_credentials bash "$root/scripts/test-frontend-pilot-proposal.sh" "$base" "$tmp/frontend-alert.json" "$tmp/frontend-fail" || rc=$?
    [[ $rc == 1 && -s $tmp/frontend-fail/frontend-junit.xml ]]

    python3 - "$tmp/frontend-pass/frontend-junit.xml" "$tmp/frontend-fail/frontend-junit.xml" <<'PYTHON'
import sys
import xml.etree.ElementTree as ET

for filename, reject in zip(sys.argv[1:], (False, True)):
    cases = list(ET.parse(filename).getroot().iter("testcase"))
    assert len(cases) == 6, [c.attrib for c in cases]
    failures = {c.get("name") for c in cases if c.find("failure") is not None or c.find("error") is not None}
    expected = {
        "announces no orders as a polite status without changing the message",
        "announces no matches as a polite status without changing the message",
    } if reject else set()
    assert failures == expected, failures
PYTHON
    printf 'Frontend proposal smoke passed: exact candidate, trusted Node tests, and STATUS/ALERT discrimination.\n'
fi


if [[ ${DEVFLOW_VERIFY_FRONTEND_PROPOSAL:-false} == true || ${DEVFLOW_VERIFY_CANDIDATE_SERVER:-false} == true ]]; then
    printf 'Testing both scoped proposals on one fullstack candidate...\n'
    without_credentials bash "$root/scripts/test-pilot-proposal.sh" --fullstack \
        "$base" "$tmp/proposal.json" "$tmp/frontend-proposal.json" "$tmp/fullstack-pass"
    fullstack=$(cat "$tmp/fullstack-pass/commit.txt")
    [[ $fullstack != "$base" && $fullstack != "$(cat "$tmp/pass/commit.txt")" &&
       $fullstack != "$(cat "$tmp/frontend-pass/commit.txt")" &&
       $fullstack == "$(cat "$tmp/fullstack-pass/backend-commit.txt")" &&
       $fullstack == "$(cat "$tmp/fullstack-pass/frontend-commit.txt")" &&
       $(cat "$tmp/fullstack-pass/base-commit.txt") == "$base" ]]
    grep -q -F '.sorted(java.util.Comparator.comparing(Order::id))' "$tmp/fullstack-pass/proposal.diff"
    grep -q -F 'message.setAttribute("role", "status");' "$tmp/fullstack-pass/proposal.diff"

    python3 - "$tmp/pass/TEST-junit-jupiter.xml" "$tmp/fullstack-pass/TEST-junit-jupiter.xml" \
        "$tmp/frontend-pass/frontend-junit.xml" "$tmp/fullstack-pass/frontend-junit.xml" <<'PYTHON'
import sys
import xml.etree.ElementTree as ET

def passed_cases(filename, count):
    cases = list(ET.parse(filename).getroot().iter("testcase"))
    assert len(cases) == count, (filename, len(cases))
    assert all(not any(c.find(tag) is not None for tag in ("error", "failure", "skipped")) for c in cases), filename
    keys = {(c.get("classname"), c.get("name")) for c in cases}
    assert len(keys) == count and all(name and clazz for clazz, name in keys), filename
    return keys

assert passed_cases(sys.argv[1], 3) == passed_cases(sys.argv[2], 3)
assert passed_cases(sys.argv[3], 6) == passed_cases(sys.argv[4], 6)
PYTHON
    without_credentials bash "$root/scripts/smoke-order-wire.sh" "$fullstack" "$tmp/order-wire"
    [[ $(cat "$tmp/order-wire/commit.txt") == "$fullstack" ]]
    printf 'Fullstack proposal smoke passed: exact same SHA for independent Java and Node tests.\n'
fi

if [[ ${DEVFLOW_VERIFY_CANDIDATE_SERVER:-false} == true ]]; then
    failed_stack=0
    without_credentials bash "$root/scripts/test-pilot-proposal.sh" --fullstack \
        "$base" "$tmp/descending.json" "$tmp/frontend-alert.json" "$tmp/fullstack-fail" || failed_stack=$?
    [[ $failed_stack == 1 && -s $tmp/fullstack-fail/TEST-junit-jupiter.xml &&
       -s $tmp/fullstack-fail/frontend-junit.xml ]]
    DEVFLOW_SMOKE_MODEL_URL="$DEVFLOW_MODEL_BASE_URL" \
        bash "$root/scripts/smoke-pilot-candidate-server.sh" "$base" "$tmp/pass" "$tmp/frontend-pass" \
        "$tmp/fullstack-pass" "$tmp/fullstack-fail"
    [[ $(sort "$tmp/approved-lanes.txt") == "$(printf 'BACKEND\nFRONTEND')" ]]
fi
