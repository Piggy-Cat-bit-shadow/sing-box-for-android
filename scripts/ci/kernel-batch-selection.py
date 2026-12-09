#!/usr/bin/env python3
"""Select and verify the kernel build batch an APK is allowed to consume.

Why this exists
---------------
The Android APK workflow used to find the kernel by NAME: query artifacts named
`android-core-<abi>[-legacy|-records]-<commit>`, filter out the expired ones and take one. That is not
an identity. Two runs of the same commit produce artifacts with the same name, so "first" (or "latest")
is a guess: it can silently package a different batch, and a later rebuild of the same commit can make
a perfectly valid lock fail - or, worse, pass the digest check because the bytes happen to match while
the batch is not the recorded one.

The lock already names the batch: `coreCommit` + `coreRunId` + `coreRunAttempt` (and the `X8664`
suffix pair for the second ABI), written together with the digests by
`release/android-libbox-binding.json`. So selection is not a search, it is an identity check:

  * resolve the run the lock names;
  * prove that run is the one the lock names - commit, attempt, conclusion;
  * prove every artifact belongs to that run and is not expired;
  * refuse, with a rebind instruction, when any of that cannot be shown.

`select` exists for the same-SHA case the review demonstrated: given a candidate list (what a
name query returns), exactly one candidate may match the locked identity. Zero matches and a
same-id-different-attempt are both refusals, never a fallback.

Nothing here knows about the digest policy; the existing record/manifest, AAR-byte and Gradle checks
keep running after this one has established WHICH batch is being checked.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import zipfile

SHA = re.compile(r"^[0-9a-f]{40}$")
ABI_KEYS = {
    "arm64": ("coreCommit", "coreRunId", "coreRunAttempt"),
    "x86_64": ("coreCommitX8664", "coreRunIdX8664", "coreRunAttemptX8664"),
}


def read_lock(path):
    values = {}
    for line in open(path, encoding="utf-8"):
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip()
    return values


def locked_identity(lock, abi):
    """Return (commit, run_id, attempt) or exit with a message that names the fix."""
    commit_key, run_key, attempt_key = ABI_KEYS[abi]
    commit = lock.get(commit_key, "")
    run_id = lock.get(run_key, "")
    attempt = lock.get(attempt_key, "")
    problems = []
    if not SHA.match(commit):
        problems.append("%s=%r is not a 40-hex commit" % (commit_key, commit))
    if not run_id.isdigit():
        problems.append("%s=%r is not a run id" % (run_key, run_id))
    if not attempt.isdigit():
        problems.append("%s=%r is not an attempt number" % (attempt_key, attempt))
    if problems:
        fail("%s; the lock cannot name its kernel batch. Rebind: write the run and attempt that "
             "produced the AARs into libbox.lock.properties and release/android-libbox-binding.json."
             % "; ".join(problems))
    return commit, int(run_id), int(attempt)


def fail(message):
    print("::error::" + message, file=sys.stderr)
    raise SystemExit(1)


def select(lock, abi, candidates):
    commit, run_id, attempt = locked_identity(lock, abi)
    seen = []
    for run in candidates:
        seen.append("id=%s head_sha=%s attempt=%s" %
                    (run.get("id"), str(run.get("head_sha"))[:12], run.get("run_attempt")))
        if run.get("id") != run_id:
            continue
        if run.get("head_sha") != commit:
            fail("run %d is not commit %s (it is %s); the lock names a different batch"
                 % (run_id, commit, run.get("head_sha")))
        if int(run.get("run_attempt") or 0) != attempt:
            fail("run %d is at attempt %s, the lock names attempt %d. Artifacts are replaced on a "
                 "re-run, so attempt %d's bytes are not what this lock recorded. Rebind the lock to "
                 "the attempt whose artifacts you verified."
                 % (run_id, run.get("run_attempt"), attempt, attempt))
        return run_id, attempt
    fail("no candidate run matches the locked batch (run %d, attempt %d, commit %s). Candidates: %s"
         % (run_id, attempt, commit, "; ".join(seen) or "none"))


def verify(lock, abi, run, artifacts, required):
    commit, run_id, attempt = locked_identity(lock, abi)
    if run.get("id") != run_id:
        fail("the resolved run is %s, the lock names %d" % (run.get("id"), run_id))
    if run.get("head_sha") != commit:
        fail("run %d is commit %s, the lock names %s" % (run_id, run.get("head_sha"), commit))
    if int(run.get("run_attempt") or 0) != attempt:
        fail("run %d is at attempt %s, the lock names attempt %d; rebind the lock to the attempt "
             "whose artifacts you verified" % (run_id, run.get("run_attempt"), attempt))
    if run.get("conclusion") != "success":
        fail("run %d concluded %r, not success; its artifacts are not a trusted source"
             % (run_id, run.get("conclusion")))

    by_name = {}
    for artifact in artifacts.get("artifacts") or []:
        by_name[artifact.get("name")] = artifact
    problems = []
    for name in required:
        artifact = by_name.get(name)
        if artifact is None:
            problems.append("run %d has no artifact %r" % (run_id, name))
            continue
        if artifact.get("expired"):
            problems.append("artifact %r has expired" % name)
        workflow_run = artifact.get("workflow_run") or {}
        if workflow_run and int(workflow_run.get("id") or 0) != run_id:
            problems.append("artifact %r belongs to run %s, not %d"
                            % (name, workflow_run.get("id"), run_id))
        head = workflow_run.get("head_sha")
        if head and head != commit:
            problems.append("artifact %r was produced at %s, not %s" % (name, head, commit))
    if problems:
        fail("; ".join(problems))
    # The identity the download has to use. `gh run download --name` resolves run+name again and would
    # silently follow a re-run to a newer attempt; an artifact id cannot.
    for name in required:
        print("artifact:%s=%d" % (name, int(by_name[name]["id"])))
    return run_id, attempt


def download(lock, abi, repo, run, artifacts, required, gh_command):
    """Fetch each required artifact BY ID, then prove the attempt did not move under us.

    Why by id: `gh run download <run> --name <name>` resolves the run and the name again, so a re-run
    between the identity check and the download hands over the newer attempt's bytes - which, with the
    kernel's `overwrite: true` uploads, can be byte-identical and pass every digest check. The artifact
    id was verified in the same listing that proved the attempt; downloading it cannot switch batches.
    The attempt is then re-read after the downloads: a re-run that started meanwhile is refused, even
    when the bytes happen to match.
    """
    commit, run_id, attempt = locked_identity(lock, abi)
    if run.get("id") != run_id or run.get("head_sha") != commit:
        fail("the run plan does not describe the locked batch")
    if int(run.get("run_attempt") or 0) != attempt:
        fail("the run plan is attempt %s, the lock names attempt %d" % (run.get("run_attempt"), attempt))

    # `--gh` may be a command line ("python fake-gh.py") so the controls can stand in for `gh`.
    gh_argv = gh_command.split()
    by_name = {artifact.get("name"): artifact for artifact in artifacts.get("artifacts") or []}
    fetched = []
    for name, destination in required:
        artifact = by_name.get(name)
        if artifact is None:
            fail("run %d has no artifact %r; refusing to fall back to another batch. Rebind the lock "
                 "to the attempt whose artifacts you verified." % (run_id, name))
        if artifact.get("expired"):
            fail("artifact %r has expired; the frozen batch cannot be downloaded. Rebind or re-produce."
                 % name)
        artifact_id = int(artifact["id"])
        os.makedirs(destination, exist_ok=True)
        archive_path = os.path.join(destination, "_artifact.zip")
        with open(archive_path, "wb") as handle:
            result = subprocess.run(
                gh_argv + ["api", "repos/%s/actions/artifacts/%d/zip" % (repo, artifact_id)],
                stdout=handle, stderr=subprocess.PIPE)
        if result.returncode != 0:
            fail("artifact %r (id %d) could not be downloaded: %s"
                 % (name, artifact_id, result.stderr.decode("utf-8", "replace").strip()))
        with zipfile.ZipFile(archive_path) as archive:
            names = archive.namelist()
            if not names:
                fail("artifact %r (id %d) downloaded empty" % (name, artifact_id))
            archive.extractall(destination)
        os.remove(archive_path)
        print("downloaded %s (artifact id %d) into %s" % (name, artifact_id, destination))
        fetched.append(name)

    # The proof that the batch did not move while we were downloading it.
    result = subprocess.run(gh_argv + ["api", "repos/%s/actions/runs/%d" % (repo, run_id),
                            "--jq", ".run_attempt"], capture_output=True)
    if result.returncode != 0:
        fail("cannot re-read run %d after the download: %s"
             % (run_id, result.stderr.decode("utf-8", "replace").strip()))
    observed = int(result.stdout.decode("utf-8").strip() or 0)
    if observed != attempt:
        fail("run %d moved to attempt %d while the artifacts were being downloaded (the lock names "
             "attempt %d). The bytes on disk may belong to the newer attempt even if they hash the "
             "same, so this build is refused. Re-run after the batch is stable, or rebind."
             % (run_id, observed, attempt))
    return run_id, attempt, fetched


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)


    download_parser = sub.add_parser("download")
    download_parser.add_argument("--lock", required=True)
    download_parser.add_argument("--abi", required=True, choices=sorted(ABI_KEYS))
    download_parser.add_argument("--repo", required=True)
    download_parser.add_argument("--run", required=True)
    download_parser.add_argument("--artifacts", required=True)
    download_parser.add_argument("--require", action="append", default=[],
                                 help="name=destination-directory")
    download_parser.add_argument("--gh", default=os.environ.get("KERNEL_GH", "gh"))

    for name in ("select", "verify"):
        command = sub.add_parser(name)
        command.add_argument("--lock", required=True)
        command.add_argument("--abi", required=True, choices=sorted(ABI_KEYS))
        if name == "select":
            command.add_argument("--runs", required=True, help="JSON with a `workflow_runs` or list")
        else:
            command.add_argument("--run", required=True, help="JSON of the run")
            command.add_argument("--artifacts", required=True, help="JSON of the run's artifacts")
            command.add_argument("--require", action="append", default=[],
                                 help="artifact name that must belong to this run")

    arguments = parser.parse_args()
    lock = read_lock(arguments.lock)


    if arguments.command == "download":
        run = json.load(open(arguments.run, encoding="utf-8"))
        artifacts = json.load(open(arguments.artifacts, encoding="utf-8"))
        required = []
        for item in arguments.require:
            name, _, destination = item.partition("=")
            required.append((name, destination))
        run_id, attempt, fetched = download(lock, arguments.abi, arguments.repo, run, artifacts,
                                            required, arguments.gh)
        print("run_id=%d" % run_id)
        print("run_attempt=%d" % attempt)
        print("artifacts=%s" % ",".join(fetched))
        return

    if arguments.command == "select":
        document = json.load(open(arguments.runs, encoding="utf-8"))
        candidates = document.get("workflow_runs") if isinstance(document, dict) else document
        run_id, attempt = select(lock, arguments.abi, candidates or [])
        print("run_id=%d" % run_id)
        print("run_attempt=%d" % attempt)
        return

    run = json.load(open(arguments.run, encoding="utf-8"))
    artifacts = json.load(open(arguments.artifacts, encoding="utf-8"))
    run_id, attempt = verify(lock, arguments.abi, run, artifacts, arguments.require)
    print("run_id=%d" % run_id)
    print("run_attempt=%d" % attempt)


if __name__ == "__main__":
    main()
