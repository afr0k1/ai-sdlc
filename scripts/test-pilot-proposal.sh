#!/usr/bin/env bash
# Materialize only typed fixture edits in a detached local worktree, then test its exact commit.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
usage() {
    printf 'Usage: %s FULL_HEAD_SHA PROPOSAL_JSON NEW_OUTPUT_DIR [--with-frontend]\n' "$0" >&2
    printf '       %s --fullstack FULL_HEAD_SHA BACKEND_PROPOSAL_JSON FRONTEND_PROPOSAL_JSON NEW_OUTPUT_DIR\n' "$0" >&2
    exit 2
}
fullstack=false
if [[ ${1:-} == --fullstack ]]; then
    fullstack=true
    shift
    [[ $# == 4 && -f $3 ]] || usage
    frontend_proposal=$3
    output=$4
else
    [[ $# == 3 || ( $# == 4 && $4 == --with-frontend ) ]] || usage
    output=$3
fi
[[ $1 =~ ^([0-9a-f]{40}|[0-9a-f]{64})$ && -f $2 && ! -e $output && ! -L $output ]] || usage
base_sha=$1
proposal=$2
if [[ $base_sha != "$(git -C "$root" rev-parse --verify 'HEAD^{commit}')" ]]; then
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
without_credentials() {
    env -u DEVFLOW_GITHUB_TOKEN -u DEVFLOW_API_TOKEN -u DEVFLOW_CI_TOKEN -u DEVFLOW_DB_URL -u DEVFLOW_DB_USER -u DEVFLOW_DB_PASSWORD "$@"
}
render_fixture() {
    local target=$1 cli=$2 input=$3 replacement=$4 entry
    entry=$(git -C "$root" ls-tree "$base_sha" -- "$target")
    if [[ $entry != '100644 blob '* ]]; then
        printf 'The pinned fixture is missing or is not a regular Git file: %s\n' "$target" >&2
        exit 2
    fi
    git -C "$root" show "$base_sha:$target" >"$scratch/source"
    without_credentials java -jar "$jar" "$cli" "--base-commit=$base_sha" "--source=$scratch/source" "--proposal=$input" \
        >"$replacement"
    [[ -s $replacement ]]
}

backend_target=examples/order-filter/src/OrderFilter.java
frontend_target=examples/order-view/src/order-view.mjs
targets=("$backend_target")
render_fixture "$backend_target" --pilot-render "$proposal" "$scratch/backend-replacement"
if $fullstack; then
    render_fixture "$frontend_target" --frontend-pilot-render "$frontend_proposal" "$scratch/frontend-replacement"
    targets+=("$frontend_target")
fi

git -C "$root" -c core.hooksPath=/dev/null worktree add --quiet --detach "$checkout" "$base_sha"
created=true
cp -- "$scratch/backend-replacement" "$checkout/$backend_target"
if $fullstack; then
    cp -- "$scratch/frontend-replacement" "$checkout/$frontend_target"
fi
git -C "$checkout" add -- "${targets[@]}"
allowed=$(printf '%s\n' "${targets[@]}")
if [[ $(git -C "$checkout" diff --cached --name-only) != "$allowed" ]]; then
    printf 'The candidate must change exactly the fixed fixture paths for its scope.\n' >&2
    exit 2
fi
git -C "$checkout" -c core.hooksPath=/dev/null -c commit.gpgsign=false \
    -c user.name='DevFlow Pilot' -c user.email='devflow-pilot@example.invalid' \
    commit --quiet --no-verify -m 'Apply typed pilot proposal'
candidate=$(git -C "$checkout" rev-parse --verify 'HEAD^{commit}')
if [[ $(git -C "$checkout" rev-list --parents -n 1 "$candidate") != "$candidate $base_sha" ||
      $(git -C "$checkout" diff-tree --no-commit-id --name-only -r "$candidate") != "$allowed" ]]; then
    printf 'The candidate commit must have the recorded base and exactly the allowed diff.\n' >&2
    exit 2
fi
mkdir -p "$checkout/build/pilot-toolchain"
cp -- "$toolchain" "$checkout/build/pilot-toolchain/"

if $fullstack; then
    backend_result=0
    frontend_result=0
    without_credentials bash "$checkout/scripts/run-pilot-tests.sh" --sorting-contract "$candidate" "$scratch/backend" || backend_result=$?
    without_credentials bash "$checkout/scripts/run-frontend-pilot-tests.sh" --accessibility-contract "$candidate" "$scratch/frontend" || frontend_result=$?
    if (( backend_result > 1 )); then exit "$backend_result"; fi
    if (( frontend_result > 1 )); then exit "$frontend_result"; fi
    if [[ ! -s $scratch/backend/TEST-junit-jupiter.xml || ! -s $scratch/frontend/frontend-junit.xml ||
          ! -s $scratch/backend/commit.txt || ! -s $scratch/frontend/commit.txt ||
          $(cat "$scratch/backend/commit.txt") != "$candidate" || $(cat "$scratch/frontend/commit.txt") != "$candidate" ]]; then
        printf 'Both complete reports must identify the same fullstack candidate commit.\n' >&2
        exit 2
    fi
    mkdir -- "$output"
    cp -- "$scratch/backend/TEST-junit-jupiter.xml" "$scratch/frontend/frontend-junit.xml" "$output/"
    cp -- "$scratch/backend/commit.txt" "$output/backend-commit.txt"
    cp -- "$scratch/frontend/commit.txt" "$output/frontend-commit.txt"
    printf '%s\n' "$candidate" >"$output/commit.txt"
    printf '%s\n' "$base_sha" >"$output/base-commit.txt"
    git -C "$checkout" diff "$base_sha" "$candidate" -- "${targets[@]}" >"$output/proposal.diff"
    if (( backend_result != 0 || frontend_result != 0 )); then exit 1; fi
    exit 0
fi

result=0
without_credentials bash "$checkout/scripts/run-pilot-tests.sh" --sorting-contract "$candidate" "$output" || result=$?
if [[ -f $output/commit.txt && $(cat "$output/commit.txt") == "$candidate" ]]; then
    printf '%s\n' "$base_sha" >"$output/base-commit.txt"
    git -C "$checkout" diff "$base_sha" "$candidate" -- "$backend_target" >"$output/proposal.diff"
fi
if [[ $result == 0 && ${4:-} == --with-frontend ]]; then
    without_credentials bash "$checkout/scripts/run-frontend-pilot-tests.sh" "$candidate" "$output/frontend"
fi
exit "$result"
