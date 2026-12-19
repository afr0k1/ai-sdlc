#!/usr/bin/env bash
# Materialize only a typed fixture edit in a detached local worktree, then test its exact commit.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
if [[ ( $# != 3 && ( $# != 4 || $4 != --with-frontend ) ) || ! $1 =~ ^([0-9a-f]{40}|[0-9a-f]{64})$ || ! -f $2 || -e $3 || -L $3 ]]; then
    printf 'Usage: %s FULL_HEAD_SHA PROPOSAL_JSON NEW_OUTPUT_DIR [--with-frontend]\n' "$0" >&2
    exit 2
fi
base_sha=$1
proposal=$2
output=$3
if [[ $base_sha != "$(git -C "$root" rev-parse --verify HEAD)" ]]; then
    printf 'Proposal base must match the checkout exactly.\n' >&2
    exit 2
fi
jar="$root/build/libs/devflow-0.1.0-SNAPSHOT.jar"
toolchain="$root/build/pilot-toolchain/junit-platform-console-standalone-1.11.4.jar"
if [[ ! -f $jar || ! -f $toolchain || -L $toolchain ]]; then
    printf 'Build with: ./gradlew bootJar preparePilotTests\n' >&2
    exit 2
fi
scratch=$(mktemp -d)
checkout="$scratch/worktree"
created=false
cleanup() {
    if $created; then
        git -C "$root" worktree remove --force "$checkout"
    fi
    rm -rf -- "$scratch"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
target=examples/order-filter/src/OrderFilter.java
entry=$(git -C "$root" ls-tree "$base_sha" -- "$target")
[[ $entry == '100644 blob '* ]]
git -C "$root" show "$base_sha:$target" >"$scratch/source"
java -jar "$jar" --pilot-render "--base-commit=$base_sha" "--source=$scratch/source" "--proposal=$proposal" \
    >"$scratch/replacement"
[[ -s $scratch/replacement ]]
git -C "$root" -c core.hooksPath=/dev/null worktree add --quiet --detach "$checkout" "$base_sha"
created=true
cp -- "$scratch/replacement" "$checkout/$target"
git -C "$checkout" add -- "$target"
if [[ $(git -C "$checkout" diff --cached --name-only) != "$target" ]]; then
    printf 'The proposal must make exactly one fixture-file change.\n' >&2
    exit 2
fi
git -C "$checkout" -c core.hooksPath=/dev/null -c commit.gpgsign=false \
    -c user.name='DevFlow Pilot' -c user.email='devflow-pilot@example.invalid' \
    commit --quiet --no-verify -m 'Apply typed pilot sort proposal'
candidate=$(git -C "$checkout" rev-parse --verify HEAD)
mkdir -p "$checkout/build/pilot-toolchain"
cp -- "$toolchain" "$checkout/build/pilot-toolchain/"
result=0
bash "$checkout/scripts/run-pilot-tests.sh" --sorting-contract "$candidate" "$output" || result=$?
if [[ -f $output/commit.txt && $(cat "$output/commit.txt") == "$candidate" ]]; then
    printf '%s\n' "$base_sha" >"$output/base-commit.txt"
    git -C "$checkout" diff "$base_sha" "$candidate" -- "$target" >"$output/proposal.diff"
fi
if [[ $result == 0 && ${4:-} == --with-frontend ]]; then
    bash "$checkout/scripts/run-frontend-pilot-tests.sh" "$candidate" "$output/frontend"
fi
exit "$result"
