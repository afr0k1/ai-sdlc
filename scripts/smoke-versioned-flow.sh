#!/usr/bin/env bash
# Exercises the packaged CLI across separate JVMs, without an LLM or GitHub.
set -euo pipefail

repo_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
jar=${1:-"$repo_dir/build/libs/devflow-0.1.0-SNAPSHOT.jar"}
if [[ $# -gt 1 || ! -f $jar ]]; then
    printf 'Usage: %s [path-to-packaged-devflow.jar]\n' "$0" >&2
    printf 'Build with: ./gradlew clean check bootJar\n' >&2
    exit 2
fi

work=$(mktemp -d "${TMPDIR:-/tmp}/devflow-smoke.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT

flow() {
    # Every invocation launches a fresh process against the same on-disk state.
    java -jar "$jar" "--flow-store=$work" "$@"
}

must_run() {
    local output
    if ! output=$(flow "$@" 2>&1); then
        printf 'CLI failed: %s\n%s\n' "$*" "$output" >&2
        exit 1
    fi
    printf '%s\n' "$output"
}

field() {
    # Accept both Linux LF and Windows CRLF when using Git Bash.
    printf '%s\n' "$1" | awk -v key="$2" '
        index($0, key "=") == 1 {
            sub(/\r$/, "")
            print substr($0, length(key) + 2)
        }'
}

expect() {
    local actual
    actual=$(field "$1" "$2")
    if [[ $actual != "$3" ]]; then
        printf 'Expected %s=%s, got %s\nCLI output:\n%s\n' "$2" "$3" "$actual" "$1" >&2
        exit 1
    fi
}

run_id() {
    local id
    id=$(field "$1" run)
    if [[ ! $id =~ ^[[:xdigit:]]{8}-[[:xdigit:]]{4}-[[:xdigit:]]{4}-[[:xdigit:]]{4}-[[:xdigit:]]{12}$ ]]; then
        printf 'Expected exactly one run UUID:\n%s\n' "$1" >&2
        exit 1
    fi
    printf '%s\n' "$id"
}

has_ux_check() {
    local executed
    executed=$(field "$1" executed)
    [[ $executed =~ (^|[^[:alnum:]_])UX_CHECK($|[^[:alnum:]_]) ]]
}

must_run --flow=publish --template=feature-v1 >/dev/null
must_run --flow=publish --template=hotfix-v1 >/dev/null
first=$(must_run --flow=start --process=feature "--request=Add order filtering")
expect "$first" version 1
expect "$first" status WAITING_REQUIREMENTS
expect "$first" revision 1
first_id=$(run_id "$first")

must_run --flow=publish --template=feature-v2 >/dev/null
old=$(must_run --flow=show "--run=$first_id")
expect "$old" version 1
expect "$old" status WAITING_REQUIREMENTS
expect "$old" revision 1
second=$(must_run --flow=start --process=feature "--request=Add order sorting")
expect "$second" version 2
expect "$second" status WAITING_REQUIREMENTS
second_id=$(run_id "$second")

revised=$(must_run --flow=revise "--run=$first_id" --revision=1 "--request=Filter only the customer's orders")
expect "$revised" revision 2
expect "$revised" status WAITING_REQUIREMENTS
if rejected=$(flow --flow=approve "--run=$first_id" --revision=1 2>&1); then
    printf 'Stale approval unexpectedly succeeded:\n%s\n' "$rejected" >&2
    exit 1
fi
unchanged=$(must_run --flow=show "--run=$first_id")
expect "$unchanged" revision 2
expect "$unchanged" version 1
expect "$unchanged" status WAITING_REQUIREMENTS

approved=$(must_run --flow=approve "--run=$first_id" --revision=2)
expect "$approved" status WAITING_REVIEW
must_run --flow=review "--run=$first_id" --revision=2 >/dev/null
closed_v1=$(must_run --flow=show "--run=$first_id")
expect "$closed_v1" status SIMULATION_COMPLETE
expect "$closed_v1" version 1
if [[ -z $(field "$closed_v1" executed) ]] || has_ux_check "$closed_v1"; then
    printf 'Feature v1 has no execution history or unexpectedly ran UX_CHECK:\n%s\n' "$closed_v1" >&2
    exit 1
fi

approved=$(must_run --flow=approve "--run=$second_id" --revision=1)
expect "$approved" status WAITING_REVIEW
must_run --flow=review "--run=$second_id" --revision=1 >/dev/null
closed_v2=$(must_run --flow=show "--run=$second_id")
expect "$closed_v2" status SIMULATION_COMPLETE
expect "$closed_v2" version 2
if ! has_ux_check "$closed_v2"; then
    printf 'Feature v2 did not run UX_CHECK:\n%s\n' "$closed_v2" >&2
    exit 1
fi

hotfix=$(must_run --flow=start --process=hotfix "--request=Restore order totals")
expect "$hotfix" version 1
expect "$hotfix" status WAITING_REVIEW
hotfix_id=$(run_id "$hotfix")
must_run --flow=review "--run=$hotfix_id" --revision=1 >/dev/null
closed_hotfix=$(must_run --flow=show "--run=$hotfix_id")
expect "$closed_hotfix" status SIMULATION_COMPLETE
if [[ -z $(field "$closed_hotfix" executed) ]] || has_ux_check "$closed_hotfix"; then
    printf 'Hotfix has no execution history or unexpectedly ran UX_CHECK:\n%s\n' "$closed_hotfix" >&2
    exit 1
fi

printf 'Smoke passed: restart recovery, immutable versions, stale approval rejection, and both routes.\n'
