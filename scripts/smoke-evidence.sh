#!/usr/bin/env bash
# Evaluate evidence from an actual Gradle-produced CI report of the current checkout.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
jar="${1:-$root/build/libs/devflow-0.1.0-SNAPSHOT.jar}"
report="$root/build/test-results/test/TEST-dev.devflow.process.PostgresJobQueueIntegrationTest.xml"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
sha=$(git -C "$root" rev-parse HEAD)

python3 - "$report" "$sha" "$work" <<'PY'
import json
import pathlib
import sys
import xml.etree.ElementTree as ET
report, sha, directory = sys.argv[1:]
cases = [case for case in ET.parse(report).getroot().iter("testcase")
         if case.get("name", "").startswith("recoversAnAbandonedClaimAndRejectsItsOldToken")]
if len(cases) != 1:
    raise SystemExit("Expected one real lease recovery test")
case = cases[0]
contract = {
    "runId": "1791576a-7862-4c12-92c7-b761dbf3ee77",
    "revision": 1,
    "commit": sha,
    "criteria": [{"id": "AC-1", "tests": [case.get("classname") + "#" + case.get("name")]}],
}
out = pathlib.Path(directory)
(out / "contract.json").write_text(json.dumps(contract), encoding="utf-8")
contract["criteria"][0]["tests"].append("EvidenceSmoke#intentionallyMissing")
(out / "missing.json").write_text(json.dumps(contract), encoding="utf-8")
PY

java -jar "$jar" --evidence "--contract=$work/contract.json" "--junit=$report" "--commit=$sha" >"$work/result.json"
jq -e --arg sha "$sha" '.passed == true and .commit == $sha and .criteria[0].tests[0].status == "PASSED"' "$work/result.json" >/dev/null

status=0
java -jar "$jar" --evidence "--contract=$work/missing.json" "--junit=$report" "--commit=$sha" >"$work/missing-result.json" || status=$?
[[ $status == 3 ]]
jq -e '.passed == false and .criteria[0].tests[1].status == "MISSING"' "$work/missing-result.json" >/dev/null

status=0
java -jar "$jar" --evidence "--contract=$work/contract.json" "--junit=$report" "--commit=$(printf '%040d' 0)" >"$work/stale.json" || status=$?
[[ $status == 2 && ! -s $work/stale.json ]]
printf 'Evidence smoke passed: real CI XML, missing test rejection and SHA matching.\n'
