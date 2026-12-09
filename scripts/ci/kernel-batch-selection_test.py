#!/usr/bin/env python3
"""The controls the reviews asked for: identity selection, and a download bound to it.

Run: python3 scripts/ci/kernel-batch-selection_test.py

The last group is the OUT-03 re-review's minimal control: after the attempt is verified, the same
artifact id starts belonging to attempt 2 with byte-identical contents. `gh run download --name` would
hand those over; downloading by the verified artifact id and re-reading the attempt must refuse.
"""

import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "kernel-batch-selection.py")

LOCK = """coreCommit=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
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
        print("      stdout: " + (result.stdout or "").strip()[-400:])
        print("      stderr: " + (result.stderr or "").strip()[-400:])
    return result


def write(directory, name, document):
    path = os.path.join(directory, name)
    with io.open(path, "w", encoding="utf-8", newline="\n") as handle:
        json.dump(document, handle)
    return path


def make_zip(path, members):
    with zipfile.ZipFile(path, "w") as archive:
        for name, payload in members.items():
            archive.writestr(name, payload)


def fake_gh(directory, attempt_sequence, archive_dir):
    """A stand-in for `gh`: serves artifact zips from disk and a scripted attempt sequence."""
    os.makedirs(directory, exist_ok=True)
    script = os.path.join(directory, "fake-gh.py")
    body = '''#!/usr/bin/env python3
import os
import sys

args = sys.argv[1:]
attempts = %r
state = os.path.join(%r, "attempt-state")
archive_dir = %r

if (len(args) >= 2 and args[0] == "api"
        and args[1].startswith("repos/fixture/actions/runs/") and "--jq" in args):
    # Every run walks the same scripted sequence, so a control can exercise either ABI.
    index = int(open(state).read()) if os.path.exists(state) else 0
    value = attempts[min(index, len(attempts) - 1)]
    open(state, "w").write(str(index + 1))
    print(value)
    sys.exit(0)

if len(args) >= 2 and args[0] == "api" and args[1].startswith("repos/fixture/actions/artifacts/"):
    artifact_id = args[1].split("/")[-2]
    path = os.path.join(archive_dir, artifact_id + ".zip")
    if not os.path.exists(path):
        sys.stderr.write("artifact not found\\n")
        sys.exit(1)
    sys.stdout.buffer.write(open(path, "rb").read())
    sys.exit(0)

sys.stderr.write("unexpected call: %%r\\n" %% (args,))
sys.exit(1)
''' % (attempt_sequence, directory, archive_dir)
    io.open(script, "w", encoding="utf-8", newline="\n").write(body)
    return sys.executable + " " + script


def main():
    directory = tempfile.mkdtemp(prefix="kernel-batch-")
    lock = os.path.join(directory, "libbox.lock.properties")
    with io.open(lock, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(LOCK)

    other_sha = "c" * 40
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

    result = run(["select", "--lock", lock, "--abi", "arm64",
                  "--runs", write(directory, "only-other.json",
                                  {"workflow_runs": [two_runs["workflow_runs"][0]]})],
                 False, "same SHA, locked run absent: refused")
    if "no candidate run matches the locked batch" not in result.stderr:
        failures.append("refusal does not name the cause")

    run(["select", "--lock", lock, "--abi", "arm64",
         "--runs", write(directory, "attempt.json",
                         {"workflow_runs": [{"id": 1001, "head_sha": "a" * 40, "run_attempt": 2,
                                             "conclusion": "success"}]})],
        False, "wrong attempt: refused")
    run(["select", "--lock", lock, "--abi", "arm64",
         "--runs", write(directory, "other-commit.json",
                         {"workflow_runs": [{"id": 1001, "head_sha": other_sha, "run_attempt": 1,
                                             "conclusion": "success"}]})],
        False, "matching id, other commit: refused")

    good_run = {"id": 2002, "head_sha": "b" * 40, "run_attempt": 1, "conclusion": "success"}
    good_artifacts = {"artifacts": [
        {"id": 5001, "name": "android-core-x86_64-b", "expired": False,
         "workflow_run": {"id": 2002, "head_sha": "b" * 40}},
    ]}
    run_path = write(directory, "run.json", good_run)
    artifacts_path = write(directory, "artifacts.json", good_artifacts)
    result = run(["verify", "--lock", lock, "--abi", "x86_64", "--run", run_path,
                  "--artifacts", artifacts_path, "--require", "android-core-x86_64-b"],
                 True, "verify: the locked batch and its artifact")
    if result.returncode == 0 and "artifact:android-core-x86_64-b=5001" not in result.stdout:
        failures.append("verify does not report the artifact id to bind to")
        print("FAIL  verify did not report the artifact id: " + result.stdout.strip())

    run(["verify", "--lock", lock, "--abi", "x86_64", "--run", run_path,
         "--artifacts", write(directory, "artifacts-expired.json",
                              {"artifacts": [{"id": 5001, "name": "android-core-x86_64-b",
                                              "expired": True,
                                              "workflow_run": {"id": 2002, "head_sha": "b" * 40}}]}),
         "--require", "android-core-x86_64-b"],
        False, "verify: an expired artifact is refused")
    run(["verify", "--lock", lock, "--abi", "x86_64", "--run", run_path,
         "--artifacts", write(directory, "artifacts-foreign.json",
                              {"artifacts": [{"id": 5001, "name": "android-core-x86_64-b",
                                              "expired": False,
                                              "workflow_run": {"id": 9999, "head_sha": "b" * 40}}]}),
         "--require", "android-core-x86_64-b"],
        False, "verify: an artifact from another run is refused")
    run(["verify", "--lock", lock, "--abi", "x86_64", "--run", run_path,
         "--artifacts", write(directory, "artifacts-missing.json", {"artifacts": []}),
         "--require", "android-core-x86_64-b"],
        False, "verify: a missing artifact is refused")

    # ---- the re-review's minimal control: the attempt moves while the same id is downloaded
    archive_dir = os.path.join(directory, "archives")
    os.makedirs(archive_dir)
    make_zip(os.path.join(archive_dir, "5001.zip"), {"libbox.aar": b"identical bytes"})

    stable = fake_gh(os.path.join(directory, "stable"), ["1", "1"], archive_dir)
    run(["download", "--lock", lock, "--abi", "x86_64", "--repo", "fixture",
         "--run", run_path, "--artifacts", artifacts_path,
         "--require", "android-core-x86_64-b=" + os.path.join(directory, "out-stable"),
         "--gh", stable],
        True, "download: a stable attempt is accepted")
    if not os.path.isfile(os.path.join(directory, "out-stable", "libbox.aar")):
        failures.append("the bound download did not extract the payload")
        print("FAIL  the bound download did not extract libbox.aar")

    transition = fake_gh(os.path.join(directory, "transition"), ["2"], archive_dir)
    result = run(["download", "--lock", lock, "--abi", "x86_64", "--repo", "fixture",
                  "--run", run_path, "--artifacts", artifacts_path,
                  "--require", "android-core-x86_64-b=" + os.path.join(directory, "out-moved"),
                  "--gh", transition],
                 False, "download: the attempt moving 1 -> 2 under identical bytes is refused")
    if "moved to attempt 2" not in result.stderr:
        failures.append("the transition refusal does not name the attempt change")

    missing_archive = fake_gh(os.path.join(directory, "missing"), ["1", "1"], archive_dir)
    os.remove(os.path.join(archive_dir, "5001.zip"))
    run(["download", "--lock", lock, "--abi", "x86_64", "--repo", "fixture",
         "--run", run_path, "--artifacts", artifacts_path,
         "--require", "android-core-x86_64-b=" + os.path.join(directory, "out-missing"),
         "--gh", missing_archive],
        False, "download: a deleted artifact is refused with a rebind hint")

    print("\n%d failure(s)" % len(failures))
    for failure in failures:
        print(" - " + failure)
    shutil.rmtree(directory, ignore_errors=True)
    raise SystemExit(1 if failures else 0)


if __name__ == "__main__":
    main()
