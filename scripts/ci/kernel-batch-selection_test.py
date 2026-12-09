#!/usr/bin/env python3
"""The two controls the review asked for: same SHA two runs, and a wrong attempt.

Run: python3 scripts/ci/kernel-batch-selection_test.py
"""

import io
import json
import os
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "kernel-batch-selection.py")

LOCK = """# a lock as the client writes it
coreCommit=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
coreRunId=1001
coreRunAttempt=1
libboxSha256=1111111111111111111111111111111111111111111111111111111111111111
libboxLegacySha256=2222222222222222222222222222222222222222222222222222222222222222
coreCommitX8664=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
coreRunIdX8664=2002
coreRunAttemptX8664=1
libboxX8664Sha256=3333333333333333333333333333333333333333333333333333333333333333
libboxLegacyX8664Sha256=4444444444444444444444444444444444444444444444444444444444444444
"""

failures = []


def run(arguments, expect_success, label):
    result = subprocess.run([sys.executable, SCRIPT, *arguments], capture_output=True, text=True,
                            encoding="utf-8")
    ok = (result.returncode == 0) == expect_success
    print(("PASS  " if ok else "FAIL  ") + label)
    if not ok:
        failures.append(label)
        print("      stdout: " + result.stdout.strip())
        print("      stderr: " + result.stderr.strip())
    return result


def write(directory, name, document):
    path = os.path.join(directory, name)
    with io.open(path, "w", encoding="utf-8", newline="\n") as handle:
        json.dump(document, handle)
    return path


def main():
    directory = tempfile.mkdtemp(prefix="kernel-batch-")
    lock = os.path.join(directory, "libbox.lock.properties")
    with io.open(lock, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(LOCK)

    other_sha = "c" * 40
    # The demonstrated case: two runs of the SAME commit, the lock names the first one.
    two_runs = {"workflow_runs": [
        {"id": 900, "head_sha": "a" * 40, "run_attempt": 1, "conclusion": "success"},
        {"id": 1001, "head_sha": "a" * 40, "run_attempt": 1, "conclusion": "success"},
    ]}
    result = run(["select", "--lock", lock, "--abi", "arm64",
                  "--runs", write(directory, "two-runs.json", two_runs)],
                 True, "same SHA, two runs: the locked run is selected")
    if result.returncode == 0 and "run_id=1001" not in result.stdout:
        failures.append("select returned the wrong run")
        print("FAIL  select returned the wrong run: " + result.stdout.strip())

    # The locked run is absent: refuse, never fall back to the other batch of the same commit.
    result = run(["select", "--lock", lock, "--abi", "arm64",
                  "--runs", write(directory, "only-other.json",
                                  {"workflow_runs": [two_runs["workflow_runs"][0]]})],
                 False, "same SHA, locked run absent: refused")
    if "no candidate run matches the locked batch" not in result.stderr:
        failures.append("refusal does not name the cause")
        print("FAIL  refusal message: " + result.stderr.strip())

    # Same run id, re-run to attempt 2: the bytes were replaced, so refuse.
    run(["select", "--lock", lock, "--abi", "arm64",
         "--runs", write(directory, "attempt.json",
                         {"workflow_runs": [{"id": 1001, "head_sha": "a" * 40, "run_attempt": 2,
                                             "conclusion": "success"}]})],
        False, "wrong attempt: refused")

    # A run of a different commit must not be accepted just because the id matches.
    run(["select", "--lock", lock, "--abi", "arm64",
         "--runs", write(directory, "other-commit.json",
                         {"workflow_runs": [{"id": 1001, "head_sha": other_sha, "run_attempt": 1,
                                             "conclusion": "success"}]})],
        False, "matching id, other commit: refused")

    # verify: the artifacts have to belong to the locked run and be unexpired.
    good_run = {"id": 2002, "head_sha": "b" * 40, "run_attempt": 1, "conclusion": "success"}
    good_artifacts = {"artifacts": [
        {"name": "android-core-x86_64-b", "expired": False,
         "workflow_run": {"id": 2002, "head_sha": "b" * 40}},
    ]}
    run_path = write(directory, "run.json", good_run)
    run(["verify", "--lock", lock, "--abi", "x86_64", "--run", run_path,
         "--artifacts", write(directory, "artifacts.json", good_artifacts),
         "--require", "android-core-x86_64-b"],
        True, "verify: the locked batch and its artifact")

    run(["verify", "--lock", lock, "--abi", "x86_64", "--run", run_path,
         "--artifacts", write(directory, "artifacts-expired.json",
                              {"artifacts": [{"name": "android-core-x86_64-b", "expired": True,
                                              "workflow_run": {"id": 2002, "head_sha": "b" * 40}}]}),
         "--require", "android-core-x86_64-b"],
        False, "verify: an expired artifact is refused")

    run(["verify", "--lock", lock, "--abi", "x86_64", "--run", run_path,
         "--artifacts", write(directory, "artifacts-foreign.json",
                              {"artifacts": [{"name": "android-core-x86_64-b", "expired": False,
                                              "workflow_run": {"id": 9999, "head_sha": "b" * 40}}]}),
         "--require", "android-core-x86_64-b"],
        False, "verify: an artifact from another run is refused")

    run(["verify", "--lock", lock, "--abi", "x86_64", "--run", run_path,
         "--artifacts", write(directory, "artifacts-missing.json", {"artifacts": []}),
         "--require", "android-core-x86_64-b"],
        False, "verify: a missing artifact is refused")

    print("\n%d failure(s)" % len(failures))
    for failure in failures:
        print(" - " + failure)
    raise SystemExit(1 if failures else 0)


if __name__ == "__main__":
    main()
