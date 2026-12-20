#!/usr/bin/env bash
# Exercises the packaged server/RAG adapters with disposable PostgreSQL and a local model API fixture.
set -euo pipefail

repo_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
jar=${1:-"$repo_dir/build/libs/devflow-0.1.0-SNAPSHOT.jar"}
if [[ $# -gt 1 || ! -f $jar ]]; then
    printf 'Usage: %s [path-to-packaged-devflow.jar]\n' "$0" >&2
    exit 2
fi
: "${DEVFLOW_DB_URL:?Set DEVFLOW_DB_URL to a disposable PostgreSQL JDBC database}"
: "${DEVFLOW_DB_USER:?Set DEVFLOW_DB_USER}"
: "${DEVFLOW_DB_PASSWORD:?Set DEVFLOW_DB_PASSWORD}"
: "${DEVFLOW_API_TOKEN:?Set DEVFLOW_API_TOKEN}"
if [[ $DEVFLOW_DB_URL != jdbc:postgresql:* || ! $DEVFLOW_API_TOKEN =~ ^[A-Za-z0-9_-]{32,128}$ ]]; then
    printf 'Expected a jdbc:postgresql: URL and a valid operator token.\n' >&2
    exit 2
fi
for tool in java curl jq python3; do
    command -v "$tool" >/dev/null || { printf 'Missing %s\n' "$tool" >&2; exit 2; }
done
port=${DEVFLOW_SMOKE_PORT:-18080}
if [[ ! $port =~ ^[1-9][0-9]{0,4}$ ]] || (( port > 65535 )); then
    printf 'DEVFLOW_SMOKE_PORT must be a TCP port from 1 to 65535.\n' >&2
    exit 2
fi
base="http://127.0.0.1:$port"
work=$(mktemp -d "${TMPDIR:-/tmp}/devflow-rag-smoke.XXXXXXXX")
server_pid=
model_pid=
stop_server() {
    if [[ -n $server_pid ]]; then
        kill "$server_pid" 2>/dev/null || true
        wait "$server_pid" 2>/dev/null || true
        server_pid=
    fi
}
cleanup() {
    local rc=$?
    stop_server
    if [[ -n $model_pid ]]; then
        kill "$model_pid" 2>/dev/null || true
        wait "$model_pid" 2>/dev/null || true
    fi
    if (( rc != 0 )); then
        for log in "$work/server.log" "$work/model.log"; do
            if [[ -f $log ]]; then tail -n 40 "$log" >&2; fi
        done
    fi
    rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# model API protocol only. No DB, API or model credentials are inherited by the fixture.
env -i "PATH=$PATH" python3 - "$work" >"$work/model.log" 2>&1 <<'PY' &
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

work = Path(sys.argv[1])


class Fixture(BaseHTTPRequestHandler):
    timeout = 5  # Socket timeout applied before headers are read.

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
                    trailer_size = 0
                    while True:
                        trailer = self.rfile.readline(4096)
                        if trailer == b"\r\n":
                            return bytes(data)
                        trailer_size += len(trailer)
                        if trailer_size > cap or not trailer.endswith(b"\r\n"):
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
        try:
            data = json.loads(self.read_payload())
            if self.path == "/v1/embeddings":
                inputs = data["input"]
                if isinstance(inputs, str):
                    inputs = [inputs]
                response = {
                    "data": [{"index": index,
                              "embedding": [1.0, 0.0] if "заказ" in value.lower() else [0.0, 1.0]}
                             for index, value in enumerate(inputs)],
                }
            elif self.path == "/v1/chat/completions":
                if data["model"] != "test-analyst":
                    raise ValueError("Requirements must use the analyst model, not the developer model")
                prompt = "\n".join(message["content"] for message in data["messages"])
                if not all(source in prompt for source in ("orders/api", "orders/access")):
                    raise ValueError("Expected retrieved orders notes in model prompt")
                if "RAG_AUDIT_SOURCE_NEVER_IN_PROMPT" in prompt:
                    raise ValueError("Audit metadata must not be sent")
                if "SMOKE_UNSUPPORTED" in prompt:
                    if "FIRST_REVISION_BEFORE_MEMORY" in prompt and "Retain RAG smoke guidance" in prompt:
                        raise ValueError("Unconfirmed guidance leaked into the first revision")
                    source_ids = ["[orders/nonexistent]"]
                    criterion = "Unsupported criterion"
                elif "SMOKE_SUPPORTED" in prompt:
                    if "Retain RAG smoke guidance" not in prompt:
                        raise ValueError("The new revision must receive project guidance")
                    source_ids = ["[orders/api]", " request "]
                    criterion = "Only show the customer's own orders"
                else:
                    raise ValueError("Unexpected requirements request")
                draft = {"goal": "Show orders", "criteria": [{"text": criterion, "sourceIds": source_ids}],
                         "questions": []}
                if "UI_COVERAGE" in prompt:
                    draft["criteria"].append({"text": "Profile language preference", "sourceIds": ["orders/access"]})
                response = {"choices": [{"message": {"role": "assistant", "content": json.dumps(draft)}}]}
                with (work / "chat.calls").open("a") as calls:
                    calls.write("chat\n")
            else:
                self.send_error(404)
                return
            body = json.dumps(response).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (KeyError, OSError, TypeError, ValueError) as error:
            self.send_error(400, str(error))


with ThreadingHTTPServer(("127.0.0.1", 0), Fixture) as server:
    (work / "model.port").write_text(str(server.server_port))
    server.serve_forever()
PY
model_pid=$!
for ((attempt=0; attempt<50; attempt++)); do
    if [[ -s $work/model.port ]]; then break; fi
    kill -0 "$model_pid" 2>/dev/null || break
    sleep 0.1
done
[[ -s $work/model.port ]] || { printf 'Local model API fixture did not start.\n' >&2; exit 1; }
model_base="http://127.0.0.1:$(cat "$work/model.port")"

start_server() {
    local attempt rag_enabled=${1:-true}
    if curl --silent --noproxy '*' --max-time 1 -o /dev/null "$base/health"; then
        printf 'Port %s already serves HTTP; choose another DEVFLOW_SMOKE_PORT.\n' "$port" >&2
        exit 1
    fi
    DEVFLOW_RAG_ENABLED=$rag_enabled java -jar "$jar" --spring.profiles.active=server --server.address=127.0.0.1 \
        "--server.port=$port" "--devflow.models.base-url=$model_base/v1" \
        --devflow.models.provider=openai-compatible --devflow.models.chat-model=test-chat \
        --devflow.models.analyst-chat-model=test-analyst \
        --devflow.models.embedding-model=test-embed --DEVFLOW_MODEL_API_KEY=fixture-key >"$work/server.log" 2>&1 &
    server_pid=$!
    for ((attempt=0; attempt<60; attempt++)); do
        kill -0 "$server_pid" 2>/dev/null || break
        if curl --silent --fail --noproxy '*' --max-time 1 -o /dev/null "$base/health"; then
            return
        fi
        sleep 1
    done
    printf 'RAG server did not become ready on %s.\n' "$base" >&2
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

assert_same() {
    if [[ $(jq -Sc . <<<"$1") != "$(jq -Sc . <<<"$2")" ]]; then
        printf 'Requirements draft changed on replay or restart.\n' >&2
        exit 1
    fi
}

assert_chat_calls() {
    local expected=$1
    if [[ $(wc -l <"$work/chat.calls") -ne $expected ]]; then
        printf 'Expected %s local model API chat calls, got:\n' "$expected" >&2
        cat "$work/chat.calls" >&2
        exit 1
    fi
}

start_server
process="feature-rag-smoke-$(date +%s)-$BASHPID-$RANDOM"
request 201 POST /api/templates "$(jq -cn --arg process "$process" \
    '{process:$process,version:1,steps:["REQUIREMENTS_APPROVAL","PLAN","IMPLEMENT","CI","REVIEW"]}')" >/dev/null
run=$(request 201 POST /api/runs "$(jq -cn --arg process "$process" \
    '{process:$process,request:"SMOKE_UNSUPPORTED FIRST_REVISION_BEFORE_MEMORY: Фильтр заказов",requirementsDraftRequired:true}')")
assert_json "$run" '.requirementsDraftRequired == true and .revision == 1 and .status == "WAITING_REQUIREMENTS"'
id=$(jq -er '.id | select(type == "string" and length > 0)' <<<"$run")
draft_path="/api/runs/$id/requirements-draft"
decisions="/api/runs/$id/decisions"

request 401 GET "$draft_path" '' no >/dev/null
request 401 POST "$draft_path" '{"revision":1}' no >/dev/null
request 204 GET "$draft_path" >/dev/null
request 409 POST "$decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
unsupported=$(request 200 POST "$draft_path" '{"revision":1}')
assert_json "$unsupported" '.revision == 1 and .spec.criteria == [] and (.spec.questions | length > 0)'
assert_same "$unsupported" "$(request 200 GET "$draft_path")"
request 409 POST "$decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
assert_chat_calls 1
request 201 POST /api/project-memory \
    '{"guidance":"Retain RAG smoke guidance","source":"RAG_AUDIT_SOURCE_NEVER_IN_PROMPT","enabled":true}' >/dev/null

revised=$(request 200 POST "/api/runs/$id/revisions" \
    '{"revision":1,"request":"SMOKE_SUPPORTED: Фильтр заказов, показывать клиенту только его заказы"}')
assert_json "$revised" '.requirementsDraftRequired == true and .revision == 2 and .status == "WAITING_REQUIREMENTS"'
request 409 POST "$draft_path" '{"revision":1}' >/dev/null
request 409 POST "$decisions" '{"revision":1,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
request 204 GET "$draft_path" >/dev/null
request 409 POST "$decisions" '{"revision":2,"decision":"APPROVE_REQUIREMENTS"}' >/dev/null
supported=$(request 200 POST "$draft_path" '{"revision":2}')
assert_json "$supported" '.revision == 2 and .spec.goal == "Show orders" and .spec.questions == []
    and .spec.criteria == [{id:"AC-1",text:"Only show the customer\u0027s own orders",sourceIds:["orders/api","request"]}]'
[[ $(jq -er '.runId' <<<"$supported") == "$id" ]]
assert_same "$supported" "$(request 200 POST "$draft_path" '{"revision":2}')"
assert_chat_calls 2

stop_server
start_server
assert_same "$supported" "$(request 200 GET "$draft_path")"
assert_same "$supported" "$(request 200 POST "$draft_path" '{"revision":2}')"
assert_chat_calls 2
approved=$(request 200 POST "$decisions" '{"revision":2,"decision":"APPROVE_REQUIREMENTS"}')
assert_json "$approved" '.revision == 2 and .requirementsApprovedRevision == 2 and .status == "WAITING_REVIEW"'
assert_same "$supported" "$(request 200 GET "$draft_path")"

stop_server
start_server false
assert_same "$supported" "$(request 200 GET "$draft_path")"
restored=$(request 200 GET "/api/runs/$id")
assert_json "$restored" '.revision == 2 and .requirementsApprovedRevision == 2 and .status == "WAITING_REVIEW"'
request 503 POST /api/runs "$(jq -cn --arg process "$process" \
    '{process:$process,request:"Not sent to the model",requirementsDraftRequired:true}')" >/dev/null
assert_chat_calls 2

if [[ ${DEVFLOW_VERIFY_RAG_UI:-false} == true ]]; then
    stop_server
    start_server
    DEVFLOW_UI_URL="$base" DEVFLOW_RAG_UI_PROCESS="$process" \
        node "$repo_dir/scripts/smoke-rag-ui.cjs"
    assert_chat_calls 4
fi

printf 'RAG server smoke passed: real model API adapters, citation checks, revision gate, idempotent drafting and restart durability.\n'
