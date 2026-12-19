#!/usr/bin/env bash
# Runs only the committed order-view fixture in a pinned offline Node container.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
image=docker.io/library/node@sha256:57701ab7c5e907b8a28c043c4ae5dad66156fc2016bc05602f07d688cf2c0202
if [[ $# == 1 && $1 == --pull-image ]]; then
    # Provision the pinned toolchain separately; running tests never pulls.
    exec docker pull "$image"
fi
accessibility=false
if [[ ${1:-} == --accessibility-contract ]]; then
    accessibility=true
    shift
fi
if [[ $# != 2 || ! $1 =~ ^([0-9a-f]{40}|[0-9a-f]{64})$ || -z $2 || -e $2 || -L $2 ]]; then
    printf 'Usage: %s [--accessibility-contract] FULL_HEAD_SHA NEW_OUTPUT_DIRECTORY\n' "$0" >&2
    exit 2
fi
expected=$1
output=$2
actual=$(git -C "$root" rev-parse --verify 'HEAD^{commit}')
if [[ $actual != "$expected" ]]; then
    printf 'Checkout SHA differs from the requested commit.\n' >&2
    exit 2
fi

scratch=$(mktemp -d)
container="devflow-frontend-${scratch##*.}-$BASHPID"
started=false
cleanup() {
    if $started; then
        docker rm -f "$container" >/dev/null 2>&1 || true
    fi
    rm -rf -- "$scratch"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -m 755 -- "$scratch/in" "$scratch/in/src" "$scratch/in/test"
paths=(examples/order-view/src/order-view.mjs examples/order-view/test/order-view.test.mjs)
if $accessibility; then
    paths+=(examples/order-view/test/order-view-accessibility.test.mjs)
fi
for path in "${paths[@]}"; do
    entry=$(git -C "$root" ls-tree "$expected" -- "$path")
    if [[ $entry != '100644 blob '* ]]; then
        printf 'The pinned fixture is missing or is not a regular Git file: %s\n' "$path" >&2
        exit 2
    fi
    staged="$scratch/in/${path#examples/order-view/}"
    git -C "$root" show "$expected:$path" >"$staged"
    chmod 0444 -- "$staged"
done

# Capture a bounded stdout stream instead of exposing a writable host directory to Node.
report="$scratch/frontend-junit.xml"
started=true
set +e
timeout --signal=TERM --kill-after=5s 90s docker run --rm --name "$container" --pull=never \
    --network=none --read-only --user 65534:65534 --cap-drop=ALL \
    --security-opt=no-new-privileges:true --pids-limit=64 --memory=512m --memory-swap=512m --cpus=1 \
    --log-driver=none \
    --tmpfs /tmp:rw,noexec,nosuid,nodev,size=64m \
    --mount "type=bind,src=$scratch/in,dst=/in,readonly" \
    --entrypoint /bin/sh "$image" -euc '
        node --check /in/src/order-view.mjs
        for path in /in/test/*.test.mjs; do node --check "$path"; done
        exec node --test --test-concurrency=1 --test-timeout=20000 --test-reporter=junit /in/test/*.test.mjs
    ' | head -c 1000001 >"$report"
pipeline=("${PIPESTATUS[@]}")
set -e
status=${pipeline[0]}
if (( pipeline[1] != 0 || $(wc -c <"$report") > 1000000 )); then
    printf 'Runner output could not be captured within the JUnit size limit.\n' >&2
    exit 2
fi
# Node exits 1 for failed tests. Export their complete report, but never a timeout or partial report.
if [[ $status != 0 && $status != 1 ]]; then
    exit "$status"
fi
if [[ ! -s $report || $(head -n 1 "$report") != '<?xml version="1.0" encoding="utf-8"?>' ||
      $(tail -n 1 "$report") != '</testsuites>' ]] ||
      ! grep -Eq '^[[:space:]]*<testcase[[:space:]]' "$report"; then
    printf 'Runner has no complete bounded JUnit report.\n' >&2
    exit 2
fi

mkdir -- "$output"
cp -- "$report" "$output/frontend-junit.xml"
printf '%s\n' "$actual" >"$output/commit.txt"
exit "$status"
