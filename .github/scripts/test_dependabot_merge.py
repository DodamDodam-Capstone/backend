"""Wrapper 패치 이외에는 기존 수동 검토를 유지한다."""

import hashlib
import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import dependabot_merge as policy


OLD = rb"""distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
distributionUrl=https\://services.gradle.org/distributions/gradle-9.9.3-bin.zip
networkTimeout=60000
retries=3
retryBackOffMs=500
validateDistributionUrl=true
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
"""
NEW = OLD.replace(b"9.9.3", b"9.9.4")
BOT = {"login": "dependabot[bot]", "id": 49699333, "type": "Bot"}
REPO = {"id": 1340757090, "full_name": "DodamDodam-Capstone/backend"}
BASE, HEAD, MERGE = "a"*40, "b"*40, "c"*40


def pull():
    return dict(number=107, user=BOT, state="open", draft=False, commits=1, changed_files=1,
                base=dict(repo=REPO, ref="development", sha=BASE), labels=[], auto_merge=None,
                head=dict(repo=REPO, ref="dependabot/gradle/development/gradle-wrapper-9.9.4", sha=HEAD),
                mergeable=True, merge_commit_sha=MERGE)


def commit():
    return dict(sha=HEAD, author=BOT, committer={"login": "web-flow", "id": 19864447},
                parents=[dict(sha=BASE)], commit=dict(verification=dict(verified=True, reason="valid")))


class PolicyTests(unittest.TestCase):
    def test_only_patch_increase(self):
        for old in (b"9.9.1", b"9.9.3"):
            self.assertEqual(policy.versions(OLD.replace(b"9.9.3", old), NEW), (old.decode(), "9.9.4"))
        for new in (b"9.9.3", b"9.9.1", b"9.10.0", b"10.0.1", b"9.9.4-rc1", b"9.9.04"):
            self.assertIsNone(policy.versions(OLD, NEW.replace(b"9.9.4", new)))

    def test_reject_extra_bytes_and_ambiguous_properties(self):
        for data in (NEW.replace(b"services", b"example"), NEW.replace(b".zip", b".zip?x"),
                     NEW.replace(b"60000", b"60001"), NEW.replace(b"-bin", b"-all"), NEW + b"\n"):
            self.assertIsNone(policy.versions(OLD, data))
        for extra in (b"distributionUrl=x\n", b"distribution\\Url=x\n", b"k=\\\n", b"x=\r"):
            self.assertIsNone(policy.versions(extra + OLD, extra + NEW))

    def test_identity_and_scope(self):
        self.assertTrue(policy.in_scope(pull()))
        for change in [dict(user={**BOT, "id": 1}), dict(user={**BOT, "type": "User"}),
                       dict(state="closed"), dict(draft=True), dict(commits=2), dict(changed_files=2),
                       dict(base={**pull()["base"], "ref": "main"}), dict(auto_merge={}),
                       dict(labels=[dict(name="Do-Not-Merge")]),
                       dict(head={**pull()["head"], "repo": {**REPO, "id": 42}})]:
            self.assertFalse(policy.in_scope({**pull(), **change}))
        self.assertTrue(policy.signed(commit()))
        for change in [dict(author=None), dict(committer=BOT), dict(parents=[]),
                       dict(commit=dict(verification=dict(verified=False, reason="invalid")))]:
            self.assertFalse(policy.signed({**commit(), **change}))

    def test_only_regular_wrapper_file(self):
        def tree(sha, **extra):
            entry = dict(path=policy.FILE, type="blob", mode="100644", sha=sha)
            return dict(tree=[{**entry, **extra}], truncated=False)

        self.assertTrue(policy.only_wrapper(tree(BASE), tree(HEAD)))
        for bad in (tree(HEAD, mode="120000"), dict(tree=[], truncated=False),
                    {**tree(HEAD), "truncated": True}, tree(HEAD, path="build.gradle.kts")):
            self.assertFalse(policy.only_wrapper(tree(BASE), bad))
        for path in ("gradle/wrapper/gradle-wrapper.jar", ".github/workflows/ci.yml"):
            mixed = tree(HEAD)
            mixed["tree"].append(dict(path=path, sha=HEAD, type="blob", mode="100644"))
            self.assertFalse(policy.only_wrapper(tree(BASE), mixed))

    def test_distribution_integrity(self):
        digest = hashlib.sha256(b"zip").hexdigest()
        with patch.object(policy, "download", side_effect=[io.BytesIO(digest.encode()), io.BytesIO(b"zip")]):
            self.assertEqual(policy.verify_zip("9.9.4"), digest)
        for checksum in (b"not-sha", b"0"*64, b"0"*100):
            with patch.object(policy, "download", side_effect=[io.BytesIO(checksum), io.BytesIO(b"zip")]):
                with self.assertRaises(ValueError):
                    policy.verify_zip("9.9.4")


    def test_review_holds_and_pagination(self):
        reviews = dict(headRefOid=HEAD, baseRefOid=BASE, reviewDecision="APPROVED",
                       latestOpinionatedReviews=dict(nodes=[], pageInfo=dict(hasNextPage=False)),
                       reviewThreads=dict(nodes=[], pageInfo=dict(hasNextPage=True, endCursor="next")))
        def result(**changes):
            return {"data": {"repository": {"pullRequest": {**reviews, **changes}}}}

        last = dict(nodes=[dict(isResolved=False)], pageInfo=dict(hasNextPage=False))
        with patch.object(policy, "api", side_effect=[result(), result(reviewThreads=last)]) as read:
            self.assertEqual(policy.review_status(pull()), "UNRESOLVED")
            self.assertEqual(read.call_args.args[1]["variables"]["cursor"], "next")
        with patch.object(policy, "api", return_value=result(reviewDecision="CHANGES_REQUESTED")):
            self.assertEqual(policy.review_status(pull()), "CHANGES_REQUESTED")

    def test_event_must_match_single_current_pr(self):
        link = dict(number=107, head=dict(sha=HEAD, repo=REPO), base=dict(sha=BASE, repo=REPO))
        run = dict(event="pull_request", head_sha=HEAD, pull_requests=[link], workflow_id=339494239,
                   path=".github/workflows/ci.yml", head_repository=REPO, repository=REPO)
        self.assertTrue(policy.matches(run, pull()))
        for change in (dict(head_sha=BASE), dict(pull_requests=[]), dict(pull_requests=[link, link]),
                       dict(event="push"), dict(path="bad"), dict(workflow_id=123),
                       dict(pull_requests=[{**link, "number": 9}])):
            self.assertFalse(policy.matches({**run, **change}, pull()))

    def test_latest_attempt_and_evidence(self):
        run = dict(id=99, run_attempt=2, workflow_id=339494239, conclusion="success", status="completed",
                   head_sha=HEAD, event="pull_request", path=".github/workflows/ci.yml",
                   head_repository=REPO, repository=REPO, pull_requests=[
                       dict(number=107, head=dict(sha=HEAD, repo=REPO), base=dict(sha=BASE, repo=REPO))])
        steps = [dict(name=name, conclusion="success") for name in (
            f"PR evidence 107 {BASE} {HEAD} {MERGE}", "Gradle SHA-256 " + "d"*64, "Gradle checks")]
        job = dict(id=15, run_attempt=2, run_id=99, head_sha=HEAD, name="backend-quality",
                   conclusion="success", steps=steps)
        check = dict(app=dict(id=15368, slug="github-actions"), head_sha=HEAD, conclusion="success",
                     name="backend-quality")
        with patch.object(policy, "get", side_effect=lambda path: check if "check-runs" in path else
                          dict(total_count=1, jobs=[job])):
            self.assertEqual(policy.evidence(run, pull()), "d"*64)
            for change in (dict(run_attempt=3), dict(conclusion="cancelled"), dict(status="in_progress")):
                self.assertFalse(policy.evidence({**run, **change}, pull()))
            check["app"]["id"] = 1
            self.assertFalse(policy.evidence(run, pull()))
            check["app"]["id"] = 15368
            steps[0]["name"] = "old merge"
            self.assertFalse(policy.evidence(run, pull()))

    def test_observe_no_write_and_stale_base(self):
        pr = pull()
        pr["mergeable_state"] = "clean"
        data = {"pulls/107": pr, "commits/" + HEAD: commit(), "git/ref/heads/development": {"object": {"sha": BASE}},
                "git/commits/" + MERGE: {"parents": [{"sha": BASE}, {"sha": HEAD}]}}
        with patch.object(policy, "get", side_effect=data.__getitem__), \
             patch.object(policy, "wrapper_change", return_value=("9.9.3", "9.9.4")), \
             patch.object(policy, "review_status", return_value="APPROVED") as review, \
             patch.object(policy, "checks", return_value=("d"*64, [(1, 1)])) as checks, \
             patch.object(policy, "rules_ok", return_value=True), \
             patch.object(policy, "verify_zip", return_value="d"*64), patch.object(policy, "api") as write:
            self.assertEqual(policy.inspect_pr(107, None, [])[0], "ELIGIBLE")
            checks.side_effect = [("d"*64, [(1, 1)]), ("d"*64, [(1, 2)])]
            self.assertEqual(policy.inspect_pr(107, None, [])[0], "WAIT")
            checks.side_effect = None
            review.side_effect = ["APPROVED", "UNRESOLVED"]
            self.assertNotEqual(policy.inspect_pr(107, None, [])[0], "ELIGIBLE")
            review.side_effect = None
            review.return_value = "REVIEW_REQUIRED"
            self.assertEqual(policy.inspect_pr(107, None, [])[0], "WAIT")
            review.return_value = "UNRESOLVED"
            self.assertEqual(policy.inspect_pr(107, None, [])[0], "MANUAL")
            data["git/commits/" + MERGE]["parents"].reverse()
            self.assertEqual(policy.inspect_pr(107, None, [])[0], "WAIT")
            pr["state"] = "closed"
            self.assertEqual(policy.inspect_pr(107, None, [])[0], "MANUAL")
            write.assert_not_called()

    def test_rules_and_publisher_drift(self):
        def rule(name, **params):
            return dict(type=name, ruleset_id=21153778, parameters=params)

        checks = [dict(context=job) for _, job in policy.WORKFLOWS.values()]
        team = dict(reviewer=dict(id=19194935, type="Team"), minimum_approvals=1, file_patterns=["/gradle*"])
        rules = [
            dict(type="pull_request", ruleset_id=27601021, parameters=dict(required_reviewers=[team])),
            rule("pull_request", required_approving_review_count=1, require_last_push_approval=True,
                 dismiss_stale_reviews_on_push=True, required_review_thread_resolution=True,
                 allowed_merge_methods=["squash"]),
            rule("required_status_checks", strict_required_status_checks_policy=True, required_status_checks=checks),
            rule("required_linear_history"), rule("non_fast_forward"), rule("deletion"),
        ]
        with patch.object(policy, "get", return_value=rules):
            self.assertTrue(policy.rules_ok())
            checks[0]["integration_id"] = 123
            self.assertFalse(policy.rules_ok())
            del checks[0]["integration_id"]
            rules.pop()
            self.assertFalse(policy.rules_ok())

    def test_latest_run_supersedes_old_success(self):
        runs = [dict(id=i+10, run_number=1, run_attempt=1, workflow_id=wid, conclusion="success")
                for i, wid in enumerate(policy.WORKFLOWS)]
        page = dict(total_count=3, workflow_runs=runs)
        with patch.object(policy, "get", return_value=page), \
             patch.object(policy, "evidence", side_effect=lambda r, _: "d"*64 if r["conclusion"] == "success" else None):
            for trigger in runs:
                self.assertEqual(policy.checks(pull(), trigger, [])[0], "d"*64)
            page["total_count"] = 4
            self.assertIsNone(policy.checks(pull(), None, []))
            runs.append({**runs[0], "id": 7, "run_number": 2, "conclusion": "cancelled"})
            self.assertIsNone(policy.checks(pull(), None, []))
            runs.pop()
            runs.append({**runs[0], "run_attempt": 2, "conclusion": "cancelled"})
            self.assertIsNone(policy.checks(pull(), runs[0], []))
            self.assertIsNone(policy.checks(pull(), None, []))

    def test_reject_redirects_and_unlinked_events(self):
        for url in ("http://services.gradle.org/a", "https://github.com.example.org/a"):
            with self.assertRaises(ValueError):
                policy.GradleRedirect().redirect_request(None, None, 302, "", {}, url)
        with patch.object(policy, "api") as requests:
            for links in ([], [{}, {}]):
                run = dict(event="pull_request", pull_requests=links)
                self.assertEqual(policy.observe(dict(repository=REPO, workflow_run=run), [])[0], "MANUAL")
            requests.assert_not_called()

    def test_prepare_only_pins_candidate_in_temporary_checkout(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            wrapper = root / "gradle-wrapper.properties"
            wrapper.write_bytes(NEW)
            env = dict(RUNNER_TEMP=directory, GITHUB_ENV=str(root/"env"), GITHUB_OUTPUT=str(root/"out"))
            with patch.dict(os.environ, env), patch.object(policy, "FILE", str(wrapper)), \
                 patch.object(policy.subprocess, "check_output", side_effect=[f"{wrapper}\n".encode(), OLD]), \
                 patch.object(policy, "checksum", return_value="d"*64):
                policy.prepare(pull())
            self.assertTrue(wrapper.read_bytes().endswith(b"distributionSha256Sum=" + b"d"*64 + b"\n"))
            home = Path((root/"env").read_text().strip().split("=", 1)[1])
            self.assertEqual(list(home.iterdir()), [])
            self.assertIn("digest=" + "d"*64, (root/"out").read_text())

    def test_final_head_change_blocks_eligibility(self):
        pr = {**pull(), "mergeable_state": "clean"}
        changed = {**pr, "head": {**pr["head"], "sha": MERGE}, "mergeable": None}
        with patch.object(policy, "get", side_effect=[
                pr, commit(), {"object": {"sha": BASE}}, {"parents": [{"sha": BASE}, {"sha": HEAD}]}, changed]), \
             patch.object(policy, "wrapper_change", return_value=("9.9.3", "9.9.4")), \
             patch.object(policy, "rules_ok", return_value=True), \
             patch.object(policy, "checks", return_value=("d"*64, [(1, 1)])), \
             patch.object(policy, "review_status", return_value="APPROVED"), \
             patch.object(policy, "verify_zip", return_value="d"*64):
            self.assertEqual(policy.inspect_pr(107, None, [])[0], "WAIT")


if __name__ == "__main__":
    unittest.main()
