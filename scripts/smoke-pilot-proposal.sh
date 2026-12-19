#!/usr/bin/env bash
# Exercises the real Spring AI adapter with a local Ollama protocol fixture.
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
        if self.path != "/api/chat":
            self.send_error(404)
            return
        self.connection.settimeout(5)
        try:
            query = json.loads(self.read_payload())
        except (ValueError, OSError):
            self.send_error(400)
            return
        pathlib.Path(sys.argv[2]).write_text(json.dumps(query, ensure_ascii=False), encoding="utf-8")
        response = json.dumps({
            "model": "qwen2.5:7b", "done": True, "done_reason": "stop",
            "message": {"role": "assistant", "content": json.dumps({"direction": "ASC"})},
        }).encode()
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
printf 'Requesting proposal from local Ollama fixture...\n'
if ! SPRING_AI_RETRY_MAX_ATTEMPTS=1 without_credentials timeout --kill-after=5s 45s java -jar "$jar" --pilot-propose "--base-commit=$base" "--source=$tmp/source.java" \
    "--task=Ascending order ID; preserve ownership and status filtering" \
    "--out=$tmp/proposal.json" "--spring.ai.ollama.base-url=http://127.0.0.1:$(cat "$tmp/port")"; then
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
scopes=()
if [[ ${DEVFLOW_VERIFY_CANDIDATE_SERVER:-false} == true ]]; then
    scopes+=(--with-frontend)
fi
without_credentials bash "$root/scripts/test-pilot-proposal.sh" "$base" "$tmp/proposal.json" "$tmp/pass" "${scopes[@]}"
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
printf 'Proposal smoke passed: structured Ollama response, exact candidate commit, and independent ASC/DESC verification.\n'

if [[ ${DEVFLOW_VERIFY_CANDIDATE_SERVER:-false} == true ]]; then
    bash "$root/scripts/smoke-pilot-candidate-server.sh" "$base" "$tmp/pass"
fi
