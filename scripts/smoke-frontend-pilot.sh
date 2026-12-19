#!/usr/bin/env bash
# Verify actual Node JUnit output with the same acceptance-evidence CLI as backend.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
jar="${1:-$root/build/libs/devflow-0.1.0-SNAPSHOT.jar}"
sha=$(git -C "$root" rev-parse --verify HEAD)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT

bash "$root/scripts/run-frontend-pilot-tests.sh" "$sha" "$tmp/report"
[[ $(cat "$tmp/report/commit.txt") == "$sha" ]]
jq -cn --arg commit "$sha" '{
    runId:"7f007e90-58ae-4e51-8ded-0ac88549565d",
    revision:1,
    commit:$commit,
    criteria:[
        {id:"AC-1",tests:["OrderView#filters orders by status and keeps the response order and input intact"]},
        {id:"AC-2",tests:["OrderView#shows distinct empty states for no orders and no filter matches"]},
        {id:"AC-3",tests:["OrderView#renders markup-shaped order IDs as plain text and replaces stale rows"]}
    ]
}' >"$tmp/contract.json"
java -jar "$jar" --evidence "--contract=$tmp/contract.json" \
    "--junit=$tmp/report/frontend-junit.xml" "--commit=$sha" >"$tmp/evaluated.json"
jq -e --arg sha "$sha" '
    .passed == true and .commit == $sha and .origin == "OPERATOR_SUPPLIED_REPORT" and
    (.criteria | length == 3 and all(.passed)) and
    ([.criteria[].tests[].status] | all(. == "PASSED"))
' "$tmp/evaluated.json" >/dev/null
printf 'Frontend pilot smoke passed: 3 isolated Node tests accepted at the exact checkout SHA.\n'
