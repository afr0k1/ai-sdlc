#!/usr/bin/env bash
# Run a checked-out pilot candidate through two isolated processes and a real JSON boundary.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
if [[ $# != 2 || ! $1 =~ ^([0-9a-f]{40}|[0-9a-f]{64})$ || -z $2 || -e $2 || -L $2 ]]; then
    printf 'Usage: %s FULL_CANDIDATE_SHA NEW_OUTPUT_DIRECTORY\n' "$0" >&2
    exit 2
fi
expected=$1
output=$2
[[ $(git -C "$root" rev-parse --verify "$expected^{commit}") == "$expected" ]]
jar="$root/build/libs/devflow-0.1.0-SNAPSHOT.jar"
[[ -f $jar && ! -L $jar ]] || { printf 'Build with: ./gradlew bootJar\n' >&2; exit 2; }

java_image=docker.io/library/eclipse-temurin@sha256:22f88be5b263ffcbe2e2d70eeea13478a6010736146194f0bfb7f68d91d5bbf1
node_image=docker.io/library/node@sha256:57701ab7c5e907b8a28c043c4ae5dad66156fc2016bc05602f07d688cf2c0202
scratch=$(mktemp -d)
container="devflow-wire-${scratch##*.}-$BASHPID"
cleanup() {
    docker rm -f "$container-java" "$container-node" >/dev/null 2>&1 || true
    rm -rf -- "$scratch"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -m 755 -- "$scratch/java" "$scratch/node" "$scratch/node/order-contract" \
    "$scratch/node/order-view" "$scratch/node/order-view/src"

blob() {
    local path=$1 target=$2 entry
    entry=$(git -C "$root" ls-tree "$expected" -- "$path")
    [[ $entry == '100644 blob '* ]] || { printf 'Missing regular pinned fixture: %s\n' "$path" >&2; return 2; }
    git -C "$root" show "$expected:$path" >"$target"
    chmod 0444 -- "$target"
}
blob examples/order-filter/src/OrderFilter.java "$scratch/java/OrderFilter.java"
blob examples/order-contract/OrderResponseProbe.java "$scratch/java/OrderResponseProbe.java"
blob examples/order-contract/order-contract.test.mjs "$scratch/node/order-contract/order-contract.test.mjs"
blob examples/order-view/src/order-view.mjs "$scratch/node/order-view/src/order-view.mjs"

# Take matching Jackson jars from the reviewed build, with no dependency fetches inside containers.
unzip -Z1 "$jar" >"$scratch/jar-files.txt"
for name in jackson-annotations jackson-core jackson-databind; do
    mapfile -t match < <(grep -E "^BOOT-INF/lib/$name-[0-9]+\.[0-9]+(\.[0-9]+)?[.]jar$" "$scratch/jar-files.txt")
    [[ ${#match[@]} == 1 ]] || { printf 'Expected exactly one %s jar in bootJar.\n' "$name" >&2; exit 2; }
    unzip -p "$jar" "${match[0]}" >"$scratch/java/$name.jar"
    chmod 0444 -- "$scratch/java/$name.jar"
done

isolated=(--rm --pull=never --network=none --read-only --user 65534:65534 --cap-drop=ALL
    --security-opt=no-new-privileges:true --pids-limit=64 --memory=512m --memory-swap=512m --cpus=1
    --log-driver=none --tmpfs /tmp:rw,noexec,nosuid,nodev,size=64m
    --tmpfs /work:rw,noexec,nosuid,nodev,size=64m,mode=1777)
timeout --signal=TERM --kill-after=5s 90s docker run "${isolated[@]}" --name "$container-java" \
    --mount "type=bind,src=$scratch/java,dst=/in,readonly" --entrypoint /bin/sh "$java_image" -euc '
        mkdir /work/classes
        javac -J-Xmx128m -J-XX:ActiveProcessorCount=2 -proc:none -encoding UTF-8 \
            -cp "/in/*" -d /work/classes /in/*.java
        java -Xmx128m -XX:ActiveProcessorCount=2 -cp "/work/classes:/in/*" OrderResponseProbe
    ' | head -c 65537 >"$scratch/wire.json"
[[ -s $scratch/wire.json ]] && (( $(wc -c <"$scratch/wire.json") <= 65536 ))
cp -- "$scratch/wire.json" "$scratch/node/order-wire.json"
chmod 0444 -- "$scratch/node/order-wire.json"
timeout --signal=TERM --kill-after=5s 90s docker run "${isolated[@]}" --name "$container-node" \
    --mount "type=bind,src=$scratch/node,dst=/in,readonly" --env DEVFLOW_ORDER_WIRE_JSON=/in/order-wire.json \
    --entrypoint node "$node_image" --test --test-concurrency=1 --test-timeout=20000 --test-reporter=junit \
    /in/order-contract/order-contract.test.mjs | head -c 1000001 >"$scratch/order-wire.xml"
[[ -s $scratch/order-wire.xml ]] && (( $(wc -c <"$scratch/order-wire.xml") <= 1000000 ))
grep -Eq '^[[:space:]]*<testcase[[:space:]]' "$scratch/order-wire.xml"
[[ $(tail -n 1 "$scratch/order-wire.xml") == '</testsuites>' ]]
mkdir -- "$output"
cp -- "$scratch/wire.json" "$scratch/order-wire.xml" "$output/"
printf '%s\n' "$expected" >"$output/commit.txt"
printf 'Order wire contract passed for %s: JVM JSON rendered by isolated Node.\n' "$expected"
