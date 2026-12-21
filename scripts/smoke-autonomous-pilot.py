#!/usr/bin/env python3
"""Exercise the packaged model adapter and real fixed tests through the public runner."""
import http.server
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading

ROOT = Path(__file__).resolve().parent.parent
SOURCE = (ROOT / "examples/order-filter/src/OrderFilter.java").read_text(encoding="utf-8")
BROKEN = SOURCE.replace(".toList();", ".notAStreamMethod().toList();")
REVERSED = SOURCE.replace(".toList();", ".sorted(java.util.Comparator.comparing(Order::id).reversed()).toList();")
FIXED = SOURCE.replace(".toList();", ".sorted(java.util.Comparator.comparing(Order::id)).toList();")
REPLIES = (BROKEN, REVERSED, FIXED)
PROGRESS = ROOT / ".devflow" / "autonomous"
PREVIOUS_LOGS = set(PROGRESS.glob("*.json"))


def progress_file():
    (new,) = set(PROGRESS.glob("*.json")) - PREVIOUS_LOGS
    return new



class Model(http.server.BaseHTTPRequestHandler):
    calls = []

    def do_POST(self):
        length = int(self.headers["Content-Length"])
        assert self.path == "/v1/chat/completions" and 0 < length < 60_000
        request = json.loads(self.rfile.read(length))
        assert request["model"] == "smoke-developer"
        prompt = request["messages"][-1]["content"]
        assert "Sort by order ID in ascending order" in prompt
        index = len(self.calls)
        state = json.loads(progress_file().read_text())
        assert state["status"] == "generating" and state["currentAttempt"] == index + 1
        assert state["baseline"] == "test_failed" and len(state["attempts"]) == index
        assert ("sortsFilteredOrdersById" in prompt, "cannot find symbol" in prompt) == (
            index in (0, 2), index == 1)
        if index:
            assert REPLIES[index - 1].strip() in prompt
        self.calls.append(index)
        output = json.dumps({"choices": [{"message": {"content": REPLIES[index]}}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(output)))
        self.end_headers()
        self.wfile.write(output)


with tempfile.TemporaryDirectory() as temp, http.server.ThreadingHTTPServer(("127.0.0.1", 0), Model) as server:
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        work = Path(temp)
        task = work / "task.txt"
        task.write_text("Sort by order ID in ascending order, preserving the existing filters.\n", encoding="utf-8")
        env = {**os.environ, "DEVFLOW_MODEL_PROVIDER": "openai-compatible",
               "DEVFLOW_MODEL_BASE_URL": f"http://127.0.0.1:{server.server_port}/v1",
               "DEVFLOW_MODEL_CHAT_MODEL": "smoke-developer", "DEVFLOW_MODEL_EMBEDDING_MODEL": "unused",
               "DEVFLOW_MODEL_API_KEY": "smoke-fixture-key"}
        result = work / "result"
        subprocess.run([sys.executable, str(ROOT / "scripts/run-autonomous-pilot.py"),
                        str(task), str(result)], env=env, cwd=ROOT, timeout=160, check=True)
        summary = json.loads((result / "result.json").read_text())
        assert summary["baseline"] == "test_failed" and summary["status"] == "ready_for_review"
        written = progress_file()
        assert json.loads(written.read_text()) == summary and written.stem == summary["id"]
        assert "Sort by order ID in ascending order" not in written.read_text()
        written.unlink()
        assert [x["status"] for x in summary["attempts"]] == ["compile_failed", "test_failed", "passed"]
        assert (result / "candidate.java").read_text() == FIXED
        assert (result / "candidate.diff").is_file() and Model.calls == [0, 1, 2]
        print("Autonomous pilot: red baseline, compile failure, assertion failure, then green independent tests.")
    finally:
        server.shutdown()
