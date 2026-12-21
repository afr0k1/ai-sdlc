#!/usr/bin/env python3
"""Generate and repair one Java source file against independent, pinned pilot tests."""

import argparse
import difflib
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import uuid

ROOT = Path(__file__).resolve().parent.parent
TARGET = "examples/order-filter/src/OrderFilter.java"
TESTS = ("examples/order-filter/test/OrderFilterTest.java",
         "examples/order-filter/test/OrderFilterSortingTest.java")
EXPECTED = {
    ("OrderFilterTest", "filtersByOwnerAndStatus()"),
    ("OrderFilterTest", "clearingStatusStillLimitsToOwner()"),
    ("OrderFilterSortingTest", "sortsFilteredOrdersById()"),
}
IMAGE = "docker.io/library/eclipse-temurin@sha256:22f88be5b263ffcbe2e2d70eeea13478a6010736146194f0bfb7f68d91d5bbf1"
JAR = ROOT / "build/libs/devflow-0.1.0-SNAPSHOT.jar"
JUNIT = ROOT / "build/pilot-toolchain/junit-platform-console-standalone-1.11.4.jar"
MODEL_ENV = ("DEVFLOW_MODEL_PROVIDER", "DEVFLOW_MODEL_BASE_URL", "DEVFLOW_MODEL_CHAT_MODEL",
             "DEVFLOW_MODEL_EMBEDDING_MODEL", "DEVFLOW_MODEL_API_KEY")
SANDBOX = r"""
cd /work
mkdir classes
ulimit -f 2048
if ! javac -J-Xmx128m -J-XX:ActiveProcessorCount=2 -proc:none -encoding UTF-8 \
    -cp /in/junit.jar -d classes /in/*.java >compiler.txt 2>&1; then
    printf 'COMPILER\n'; head -c 6000 compiler.txt
    exit 0
fi
status=0
java -Xmx128m -XX:ActiveProcessorCount=2 -jar /in/junit.jar execute \
    --disable-banner --disable-ansi-colors --details=none --fail-if-no-tests \
    --class-path=classes --reports-dir=/work/reports \
    --select-class=OrderFilterTest --select-class=OrderFilterSortingTest >console.txt 2>&1 || status=$?
[ "$status" -le 1 ] && [ -f reports/TEST-junit-jupiter.xml ] \
    && [ ! -L reports/TEST-junit-jupiter.xml ] \
    && [ "$(wc -c <reports/TEST-junit-jupiter.xml)" -le 1000000 ] || exit 70
printf 'JUNIT\n%s\n' "$status"
head -c 1000000 reports/TEST-junit-jupiter.xml
"""


def git(*args):
    return subprocess.check_output(
        ["git", "-c", "core.hooksPath=/dev/null", "-C", str(ROOT), *args],
        env={"PATH": os.environ["PATH"], "LC_ALL": "C", "GIT_CONFIG_NOSYSTEM": "1",
             "GIT_CONFIG_GLOBAL": "/dev/null"}, timeout=15)


def pinned(base, path):
    entry = git("ls-tree", base, "--", path)
    if not entry.startswith(b"100644 blob "):
        raise ValueError(f"{path} is not a regular pinned source")
    return git("show", f"{base}:{path}")


def verify(docker, sandbox_env, directory, source, tests, junit):
    stage = directory / "inputs"
    stage.mkdir(mode=0o755)
    for name, body in {Path(TARGET).name: source, **tests}.items():
        (stage / name).write_bytes(body)
        (stage / name).chmod(0o444)
    shutil.copyfile(junit, stage / "junit.jar")
    (stage / "junit.jar").chmod(0o444)
    # No host-writable bind mounts, no model credentials, no network, no auto-pull.
    name = "devflow-autonomous-" + directory.parent.name + "-" + directory.name
    args = [docker, "run", "--rm", "--name", name, "--pull=never", "--network=none",
            "--read-only", "--user", "65534:65534", "--cap-drop=ALL",
            "--security-opt=no-new-privileges:true", "--pids-limit=64", "--memory=512m",
            "--memory-swap=512m", "--cpus=1", "--log-driver=none",
            "--tmpfs", "/tmp:rw,noexec,nosuid,nodev,size=32m,mode=1777",
            "--tmpfs", "/work:rw,noexec,nosuid,nodev,size=64m,mode=1777",
            "--mount", f"type=bind,src={stage},dst=/in,readonly",
            "--entrypoint", "/bin/sh", IMAGE, "-euc", SANDBOX]
    try:
        output = subprocess.run(args, env=sandbox_env, check=True, stdout=subprocess.PIPE,
                                timeout=90).stdout
    except (subprocess.TimeoutExpired, KeyboardInterrupt):
        subprocess.run([docker, "rm", "-f", name], env=sandbox_env,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=10)
        raise
    if output.startswith(b"COMPILER\n"):
        diagnostics = output[9:].decode("utf-8", errors="replace")
        (directory / "compiler.txt").write_text(diagnostics, encoding="utf-8")
        return "compile_failed", diagnostics
    prefix, status, report = output.split(b"\n", 2)
    if prefix != b"JUNIT" or status not in (b"0", b"1") or b"<!DOCTYPE" in report or b"<!ENTITY" in report or len(report) > 1_000_000:
        raise ValueError("Invalid independent JUnit result")
    results = ET.fromstring(report).findall(".//testcase")
    if len(results) != len(EXPECTED) or {(test.get("classname"), test.get("name")) for test in results} != EXPECTED:
        raise ValueError("Missing or unexpected fixed acceptance tests")
    failures = []
    for case in results:
        for tag in ("failure", "error", "skipped"):
            for item in case.findall(tag):
                failures.append(f"{case.get('name')}: {item.get('message') or tag}")
    if bool(failures) != (status == b"1"):
        raise ValueError("Runner status and JUnit results disagree")
    (directory / "junit.xml").write_bytes(report)
    return ("test_failed", "\n".join(failures)) if failures else ("passed", "")


def bounded_feedback(value):
    return value.replace("\0", "").encode("utf-8")[:6000].decode("utf-8", errors="ignore")


def digest(source):
    return subprocess.check_output(["git", "-C", str(ROOT), "hash-object", "--stdin"],
                                   input=source, timeout=15).decode().strip()


def replace_json(path, value):
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as file:
        temporary = Path(file.name)
        try:
            json.dump(value, file, ensure_ascii=False, indent=2)
            file.write("\n")
            file.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


class Progress:
    def __init__(self, base, output, max_attempts):
        folder = ROOT / ".devflow" / "autonomous"
        if folder.is_symlink() or folder.parent.is_symlink():
            raise ValueError("Autonomous progress directory cannot be a symbolic link")
        folder.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.id = str(uuid.uuid4())
        self.path = folder / (self.id + ".json")
        self.output = output / "result.json"
        self.summary = {"id": self.id, "baseCommit": base, "target": TARGET,
                        "maxAttempts": max_attempts, "currentAttempt": 0, "attempts": []}
        self.record("checking_baseline")

    def record(self, status, **changes):
        self.summary.update(changes, status=status,
                            updatedAt=datetime.now(timezone.utc).isoformat())
        replace_json(self.output, self.summary)
        replace_json(self.path, self.summary)


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("approved_task", type=Path, help="UTF-8 file containing already approved requirements")
    parser.add_argument("new_output_dir", type=Path, help="new directory for candidate and evidence")
    parser.add_argument("--attempts", type=int, choices=range(1, 4), default=3)
    args = parser.parse_args()
    with args.approved_task.open("rb") as stream:
        task = stream.read(8_001)
    if not task.strip() or len(task) > 8_000 or b"\0" in task:
        raise ValueError("Approved requirements must contain 1–8000 UTF-8 bytes")
    task.decode("utf-8")
    docker = shutil.which("docker")
    if not docker or not JAR.is_file() or not JUNIT.is_file():
        raise ValueError("Requires local Docker and ./gradlew bootJar preparePilotTests; no host test fallback")
    base = git("rev-parse", "--verify", "HEAD^{commit}").decode().strip()
    if not re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", base):
        raise ValueError("Invalid pinned checkout")
    original = pinned(base, TARGET)
    tests = {Path(path).name: pinned(base, path) for path in TESTS}
    output = args.new_output_dir.absolute()
    output.mkdir(mode=0o700)
    progress = Progress(base, output, args.attempts)
    try:
        return execute(progress, docker, output, task, original, tests)
    except KeyboardInterrupt:
        progress.record("interrupted")
        return 130
    except Exception:
        progress.record("failed")
        raise


def execute(progress, docker, output, task, original, tests):
    # Work in a private local scratch directory; Docker and the model get different clean envs.
    with tempfile.TemporaryDirectory(prefix="devflow-auto-") as temp:
        work = Path(temp)
        env = {"PATH": os.environ["PATH"], "HOME": str(work), "LANG": "C.UTF-8"}
        model = {**env, **{key: os.environ[key] for key in MODEL_ENV if key in os.environ}}
        if "," in str(work) or "\n" in str(work):
            raise ValueError("Unsupported scratch directory for the container mount")
        (work / "task.txt").write_bytes(task)

        def check(source, label):
            checkdir = work / label
            checkdir.mkdir()
            result, feedback = verify(docker, env, checkdir, source, tests, JUNIT)
            for artifact in ("junit.xml", "compiler.txt"):
                if (checkdir / artifact).is_file():
                    shutil.copyfile(checkdir / artifact, output / f"{label}-{artifact}")
            return result, feedback

        status, feedback = check(original, "baseline")
        progress.summary["baseline"] = status
        if status != "test_failed":
            progress.record("already_passes" if status == "passed" else "invalid_baseline")
            return 0 if status == "passed" else 2
        previous = original
        for index in range(1, progress.summary["maxAttempts"] + 1):
            progress.record("generating", currentAttempt=index)
            label = f"attempt-{index}"
            current_file, notes, generated = (work / (label + suffix) for suffix in (".current", ".txt", ".java"))
            current_file.write_bytes(previous)
            notes.write_text(bounded_feedback(feedback), encoding="utf-8")
            subprocess.run(["java", "-jar", str(JAR), "--autonomous-edit",
                            f"--source={current_file}", f"--task-file={work / 'task.txt'}",
                            f"--feedback={notes}", f"--out={generated}"],
                           cwd=ROOT, env=model, check=True, timeout=45)
            source = generated.read_bytes()
            if source == previous:
                status, feedback = "no_change", "No change; address the last failure. " + feedback
            else:
                progress.record("checking_attempt")
                status, feedback = check(source, label)
            progress.summary["attempts"].append({"number": index, "status": status, "blob": digest(source)})
            if status == "passed":
                (output / "candidate.diff").write_text("".join(difflib.unified_diff(
                    original.decode().splitlines(keepends=True), source.decode().splitlines(keepends=True),
                    "a/" + TARGET, "b/" + TARGET)), encoding="utf-8")
                (output / "candidate.java").write_bytes(source)
                progress.record("ready_for_review")
                return 0
            previous = source
            if index < progress.summary["maxAttempts"]:
                progress.record("retrying")
        progress.record("attempts_exhausted")
        return 3


if __name__ == "__main__":
    try:
        sys.exit(run())
    except (OSError, ValueError, ET.ParseError, subprocess.SubprocessError) as error:
        print(f"DevFlow autonomous pilot stopped: {error}", file=sys.stderr)
        sys.exit(2)
