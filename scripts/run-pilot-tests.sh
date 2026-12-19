#!/usr/bin/env bash
# Runs only the fixed order-filter fixture sources from the exact checkout.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
image=docker.io/library/eclipse-temurin@sha256:22f88be5b263ffcbe2e2d70eeea13478a6010736146194f0bfb7f68d91d5bbf1
if [[ $# == 1 && $1 == --pull-image ]]; then
    # Provision the pinned toolchain separately; the test invocation never pulls.
    exec docker pull "$image"
fi
sorting=false
if [[ ${1:-} == --sorting-contract ]]; then
    sorting=true
    shift
fi
if [[ $# != 2 || ! $1 =~ ^([0-9a-f]{40}|[0-9a-f]{64})$ || -z $2 || -e $2 || -L $2 ]]; then
    printf 'Usage: %s [--sorting-contract] FULL_HEAD_SHA NEW_OUTPUT_DIRECTORY\n' "$0" >&2
    exit 2
fi
expected=$1
output=$2
actual=$(git -C "$root" rev-parse --verify HEAD)
if [[ $actual != "$expected" ]]; then
    printf 'Checkout SHA differs from the requested commit.\n' >&2
    exit 2
fi
junit="$root/build/pilot-toolchain/junit-platform-console-standalone-1.11.4.jar"
if [[ ! -f $junit || -L $junit ]]; then
    printf 'Prepare the JUnit toolchain first: ./gradlew preparePilotTests\n' >&2
    exit 2
fi

scratch=$(mktemp -d)
container="devflow-pilot-${scratch##*.}-$BASHPID"
run_docker=false
cleanup() {
    if $run_docker; then
        docker rm -f "$container" >/dev/null 2>&1 || true
    fi
    rm -rf -- "$scratch"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -m 755 -- "$scratch/in"
mkdir -m 777 -- "$scratch/out" # Parent is 0700. The anonymous container UID can write only this mount.
cp -- "$junit" "$scratch/in/junit.jar"
files=(examples/order-filter/src/OrderFilter.java examples/order-filter/test/OrderFilterTest.java)
selectors=(--select-class=OrderFilterTest)
if $sorting; then
    files+=(examples/order-filter/test/OrderFilterSortingTest.java)
    selectors+=(--select-class=OrderFilterSortingTest)
fi
for path in "${files[@]}"; do
    entry=$(git -C "$root" ls-tree "$expected" -- "$path")
    if [[ $entry != '100644 blob '* ]]; then
        printf 'The pinned fixture is missing or is not a regular Git file: %s\n' "$path" >&2
        exit 2
    fi
    git -C "$root" show "$expected:$path" >"$scratch/in/${path##*/}"
done
chmod 0444 -- "$scratch/in/"*

status=0
run_docker=true
timeout --signal=TERM --kill-after=5s 90s docker run --rm --name "$container" --pull=never \
    --network=none --read-only --user 65534:65534 --cap-drop=ALL \
    --security-opt=no-new-privileges:true --pids-limit=64 --memory=512m --memory-swap=512m --cpus=1 \
    --log-driver=none \
    --tmpfs /tmp:rw,noexec,nosuid,nodev,size=64m \
    --tmpfs /work:rw,noexec,nosuid,nodev,size=64m,mode=1777 \
    --mount "type=bind,src=$scratch/in,dst=/in,readonly" \
    --mount "type=bind,src=$scratch/out,dst=/out" \
    --entrypoint /bin/sh "$image" -euc '
        mkdir /work/classes
        javac -J-Xmx128m -J-XX:ActiveProcessorCount=2 -proc:none -encoding UTF-8 \
            -cp /in/junit.jar -d /work/classes /in/*.java
        java -Xmx128m -XX:ActiveProcessorCount=2 -jar /in/junit.jar execute \
            --disable-banner --disable-ansi-colors --details=none --fail-if-no-tests \
            --class-path=/work/classes --reports-dir=/out "$@"
    ' devflow "${selectors[@]}" || status=$?

# Do not export artifacts from a killed, timed-out, or otherwise failed container.
# JUnit exit 1 is a completed test run with failures; preserve its report and exit code.
if [[ $status != 0 && $status != 1 ]]; then
    exit "$status"
fi
report="$scratch/out/TEST-junit-jupiter.xml"
if [[ ! -f $report || ! -s $report || -L $report ]] || (( $(wc -c <"$report") > 1000000 )); then
    printf 'Runner has no valid bounded JUnit report.\n' >&2
    exit 2
fi
mkdir -- "$output"
cp -- "$report" "$output/TEST-junit-jupiter.xml"
printf '%s\n' "$actual" >"$output/commit.txt"
exit "$status"
