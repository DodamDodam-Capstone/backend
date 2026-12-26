"""검증한 Dependabot 업데이트의 승인 예외와 일반 승인 경로를 구분한다."""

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
                mergeable=True, merge_commit_sha=MERGE, mergeable_state="clean")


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
        for branch in ("dependabot/docker/development/eclipse-temurin-25",
                       "dependabot/gradle/development/other-4.2.1", "feature/manual"):
            self.assertFalse(policy.in_scope({**pull(), "head": {**pull()["head"], "ref": branch}}))

    def test_only_modified_regular_files(self):
        def tree(sha, **extra):
            entry = dict(path=policy.FILE, type="blob", mode="100644", sha=sha)
            return dict(tree=[{**entry, **extra}], truncated=False)

        self.assertEqual(policy.modified_files(tree(BASE), tree(HEAD)), {policy.FILE: (BASE, HEAD)})
        for bad in (tree(HEAD, mode="120000"), dict(tree=[], truncated=False),
                    {**tree(HEAD), "truncated": True}, tree(HEAD, path="build.gradle.kts")):
            self.assertFalse(policy.modified_files(tree(BASE), bad))
        for path in ("gradle/wrapper/gradle-wrapper.jar", ".github/workflows/ci.yml"):
            mixed = tree(HEAD)
            mixed["tree"].append(dict(path=path, sha=HEAD, type="blob", mode="100644"))
            self.assertFalse(policy.modified_files(tree(BASE), mixed))

    def test_boot_patch_requires_exact_plugin_only(self):
        old = b'    id("org.springframework.boot") version "4.2.0"\n'
        new = old.replace(b"4.2.0", b"4.2.1")
        ref = "dependabot/gradle/development/org.springframework.boot-4.2.1"
        self.assertEqual(policy.classify(ref, {"build.gradle.kts": (old, new)}), ("4.2.0", "4.2.1"))
        for version in ("4.2.0", "4.3.0", "5.0.0", "4.2.1-RC1"):
            self.assertFalse(policy.classify(ref[:-5] + version, {
                "build.gradle.kts": (old, old.replace(b"4.2.0", version.encode()))}))
        for bad in ({"build.gradle.kts": (old, new + b"// extra")},
                    {"build.gradle.kts": (old, new), policy.FILE: (OLD, NEW)},
                    {"Dockerfile": (old, new)}):
            self.assertFalse(policy.classify(ref, bad))
        self.assertFalse(policy.classify(ref + "2", {"build.gradle.kts": (old, new)}))
        plugin = b'    id("io.spring.dependency-management") version "1.1.7"\n'
        update = {"build.gradle.kts": (old + plugin, old + plugin.replace(b"1.1.7", b"1.1.8"))}
        branch = "dependabot/gradle/development/io.spring.dependency-management-1.1.8"
        self.assertEqual(policy.classify(branch, update), ("1.1.7", "1.1.8"))
        self.assertFalse(policy.classify(ref[:-5] + "1.1.8", update))

    def test_pinned_action_same_dependency_in_multiple_workflows(self):
        ref = "dependabot/github_actions/development/actions/checkout-7.1.0"
        old = f"      - uses: actions/checkout@{BASE} # v7.0.1\n".encode()
        new = f"      - uses: actions/checkout@{HEAD} # v7.1.0\n".encode()
        paths = [".github/workflows/ci.yml", ".github/workflows/pr-title.yml"]
        def resolve(path):
            return {"sha": {"repos/actions/checkout/commits/v7.0.1": BASE,
                            "repos/actions/checkout/commits/v7.1.0": HEAD}[path]}

        with patch.object(policy, "api", side_effect=resolve):
            self.assertEqual(policy.classify(ref, {path: (old*2, new*2) for path in paths}),
                             ("7.0.1", "7.1.0"))
            for bad in (new + b"  run: echo other\n", new.replace(b"actions/", b"other/"),
                        new.replace(HEAD.encode(), MERGE.encode()), new.replace(b" # v7.1.0", b"")):
                self.assertFalse(policy.classify(ref, {paths[0]: (old, bad)}))
            self.assertFalse(policy.classify(ref, {"Dockerfile": (old, new)}))
            self.assertFalse(policy.classify(ref.replace("7.1.0", "8.0.0"), {
                paths[0]: (old, new.replace(b"7.1.0", b"8.0.0"))}))
            self.assertFalse(policy.classify(ref, {paths[0]: (old, new), paths[1]: (OLD, NEW)}))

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
        approval = dict(state="APPROVED", author={"__typename": "User"}, commit={"oid": HEAD},
                        authorAssociation="MEMBER")
        reviews["reviewThreads"] = dict(nodes=[], pageInfo=dict(hasNextPage=False))
        for change in (dict(author={"__typename": "Bot"}), dict(commit={"oid": BASE}),
                       dict(authorAssociation="NONE"), dict(state="DISMISSED"), dict(author=None), {}):
            reviews["latestOpinionatedReviews"]["nodes"] = [{**approval, **change}]
            with patch.object(policy, "api", return_value=result(reviewDecision=None)):
                self.assertEqual(policy.review_status(pull()), "REVIEW_REQUIRED" if change else "APPROVED")
        with patch.object(policy, "api", return_value=result(reviewDecision="REVIEW_REQUIRED")):
            self.assertEqual(policy.review_status(pull()), "REVIEW_REQUIRED")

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
            boot = {**pull(), "head": {**pull()["head"],
                    "ref": "dependabot/gradle/development/org.springframework.boot-4.2.1"}}
            steps[1]["conclusion"] = "skipped"
            self.assertTrue(policy.evidence(run, boot))
            self.assertFalse(policy.evidence(run, pull()))
            steps[2]["conclusion"] = "failure"
            self.assertFalse(policy.evidence(run, boot))
            steps[1]["conclusion"] = steps[2]["conclusion"] = "success"
            for change in (dict(run_attempt=3), dict(conclusion="cancelled"), dict(status="in_progress")):
                self.assertFalse(policy.evidence({**run, **change}, pull()))
            check["app"]["id"] = 1
            self.assertFalse(policy.evidence(run, pull()))
            check["app"]["id"] = 15368
            steps[0]["name"] = "old merge"
            self.assertFalse(policy.evidence(run, pull()))

    def test_observe_no_write_and_stale_base(self):
        pr = pull()
        data = {"pulls/107": pr, "commits/" + HEAD: commit(), "git/ref/heads/development": {"object": {"sha": BASE}},
                "git/commits/" + MERGE: {"parents": [{"sha": BASE}, {"sha": HEAD}]}}
        with patch.object(policy, "get", side_effect=data.__getitem__), \
             patch.object(policy, "candidate", return_value=("9.9.3", "9.9.4")), \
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
        checks = [dict(context=job) for _, job in policy.WORKFLOWS.values()]
        reviewer = dict(reviewer=dict(id=19194935, type="Team"), minimum_approvals=1)
        other = ["AGENTS.md", "CLAUDE.md", "CODEOWNERS", "/docs/AGENT_*.md", "/docs/TEAM_WORKFLOW_GUIDE.md",
                 "/scripts/**", "/src/main/resources/**", "/src/main/java/com/dodamdodam/backend/auth/**",
                 "/src/main/java/com/dodamdodam/backend/guardian/**", "/src/main/java/com/dodamdodam/backend/global/**",
                 "**/infrastructure/**", "/compose.yaml"]
        shared = ["/gradle*", "/*.gradle.kts", "/.github/**"]
        selective = shared + ["!/gradle/", "/gradle/**", "!/gradle/wrapper/", "/gradle/wrapper/**",
                              "!/.github/workflows/", "/.github/workflows/**", "!/" + policy.FILE,
                              "!/build.gradle.kts", "!/.github/workflows/*.yml", "!/.github/workflows/*.yaml"]

        def approval(id_, patterns, **params):
            owners = [{**reviewer, "file_patterns": patterns}] if patterns else []
            return dict(type="pull_request", ruleset_id=id_, parameters=dict(
                allowed_merge_methods=["squash"], required_reviewers=owners, **params))

        rules = [approval(21153778, [], required_approving_review_count=1, require_last_push_approval=True,
                          dismiss_stale_reviews_on_push=True, required_review_thread_resolution=True),
                 approval(27601021, shared + other),
                 approval(30548775, other, required_review_thread_resolution=True),
                 approval(30548960, selective),
                 dict(type="required_status_checks", ruleset_id=30548775, parameters=dict(
                      strict_required_status_checks_policy=True, required_status_checks=checks))]
        rules.extend(dict(type=name, ruleset_id=30548775)
                     for name in ("required_linear_history", "non_fast_forward", "deletion"))
        with patch.object(policy, "get", return_value=rules):
            self.assertTrue(policy.rules_ok())
            for obj, change in [
                (rules[0]["parameters"], dict(required_approving_review_count=0)),
                (rules[0]["parameters"], dict(require_last_push_approval=False)),
                (rules[1]["parameters"], dict(required_reviewers=[])),
                (rules[2]["parameters"], dict(required_review_thread_resolution=False)),
                (rules[2]["parameters"], dict(required_reviewers=[])),
                (rules[3]["parameters"]["required_reviewers"][0], dict(file_patterns=selective + ["!/.github/**"])),
                (rules[4]["parameters"], dict(strict_required_status_checks_policy=False)),
                (checks[0], dict(integration_id=123)),
                (rules[4], dict(ruleset_id=21153778)),
            ]:
                with patch.dict(obj, change):
                    self.assertFalse(policy.rules_ok())
            rules.pop()
            self.assertFalse(policy.rules_ok())

    def test_ci_completion_only_allows_verified_patches_without_approval(self):
        pr = {**pull(), "mergeable_state": "blocked"}
        link = dict(number=107, head=pr["head"], base=pr["base"])
        run = dict(event="pull_request", head_sha=HEAD, pull_requests=[link], workflow_id=339494239,
                   path=".github/workflows/ci.yml", head_repository=REPO, repository=REPO,
                   status="completed", conclusion="success", head_branch=pr["head"]["ref"])
        event = dict(repository=REPO, workflow_run=run)
        data = {"pulls/107": pr, "commits/" + HEAD: commit(), "git/ref/heads/development": {"object": {"sha": BASE}},
                "git/commits/" + MERGE: {"parents": [{"sha": BASE}, {"sha": HEAD}]}}
        env = dict(GITHUB_EVENT_NAME="workflow_run", GITHUB_REF="refs/heads/main",
                   DEPENDABOT_PATCH_CLIENT_ID="42", DEPENDABOT_PATCH_TOKEN="test-token")
        with patch.dict(os.environ, env), patch.object(policy, "get", side_effect=data.__getitem__), \
             patch.object(policy, "candidate", return_value=("9.9.3", "9.9.4")) as diff, \
             patch.object(policy, "rules_ok", return_value=True) as rules, \
             patch.object(policy, "review_status", return_value="REVIEW_REQUIRED") as review, \
             patch.object(policy, "checks", return_value=("d"*64, [(1, 1)])) as checks, \
             patch.object(policy, "verify_zip", return_value="d"*64) as verify, \
             patch.object(policy, "api", return_value={"merged": True, "sha": MERGE}) as write:
            self.assertEqual(policy.observe(event, [])[0], "READY")
            self.assertEqual(policy.inspect_pr(107, None, [], merge=True)[0], "WAIT")
            for obj, change in [
                (os.environ, dict(GITHUB_EVENT_NAME="workflow_dispatch")),
                (os.environ, dict(GITHUB_REF="refs/heads/development")),
                (os.environ, dict(DEPENDABOT_PATCH_CLIENT_ID="")),
                (os.environ, dict(DEPENDABOT_PATCH_TOKEN="")),
                (pr, dict(labels=[{"name": "do-not-merge"}])),
                (pr, dict(mergeable_state="dirty")), (pr, dict(changed_files=2)),
                (pr, dict(head={**pr["head"], "ref": policy.GRADLE + "org.springframework.boot-" + "4.2.1"})),
                (pr, dict(head={**pr["head"], "ref": policy.ACTIONS + "actions/checkout-7.0.2"})),
                (run, dict(conclusion="failure")), (run, dict(head_sha=BASE)),
                (run, dict(workflow_id=5)), (run, dict(pull_requests=[])),
                (event, dict(repository={**REPO, "id": 1})),
            ]:
                with patch.dict(obj, change):
                    self.assertNotEqual(policy.observe(event, [], immediate=True)[0], "MERGED")
            for mock, values in ((review, ["CHANGES_REQUESTED"]), (review, ["UNRESOLVED"]),
                                 (review, ["STALE"]), (review, ["INCOMPLETE"]), (review, [None]),
                                 (review, ["REVIEW_REQUIRED", "CHANGES_REQUESTED"]),
                                 (rules, [True, False]), (diff, [None]), (checks, [None]),
                                 (checks, [("d"*64, [(1, 1)]), ("d"*64, [(1, 2)])]), (verify, ["e"*64])):
                mock.side_effect = values
                self.assertNotEqual(policy.observe(event, [], immediate=True)[0], "MERGED")
                mock.side_effect = None
            write.assert_not_called()
            self.assertEqual(policy.observe(event, [], immediate=True)[0], "MERGED")
            rules.assert_called_with()
            write.assert_called_once_with(f"repos/{policy.REPO}/pulls/107/merge",
                                          {"sha": HEAD, "merge_method": "squash"}, method="PUT", token="test-token")
            with patch.dict(pr, state="closed"):
                self.assertEqual(policy.observe(event, [], immediate=True)[0], "MANUAL")
                self.assertEqual(write.call_count, 1)
            for prefix, before, after, allowed in [
                (policy.GRADLE + "org.springframework.boot-", "4.2.0", "4.2.1", True),
                ("dependabot/gradle/development/io.spring.dependency-management-", "1.1.7", "1.1.8", True),
                (policy.ACTIONS + "actions/checkout-", "7.0.1", "7.0.2", True),
                (policy.ACTIONS + "actions/checkout-", "7.0.1", "7.1.0", False),
            ]:
                with self.subTest(prefix=prefix, after=after):
                    pr["head"]["ref"] = run["head_branch"] = prefix + after
                    diff.return_value = before, after
                    write.reset_mock()
                    verify.reset_mock()
                    self.assertEqual(policy.observe(event, [], immediate=True)[0] == "MERGED", allowed)
                    self.assertEqual(write.call_count, int(allowed))
                    verify.assert_not_called()
            # 마이너는 승인 후에만 기존 예약 실행으로 병합한다.
            review.return_value = "APPROVED"
            pr["mergeable_state"] = "clean"
            self.assertEqual(policy.inspect_pr(107, None, [], merge=True)[0], "MERGED")
            self.assertNotIn("token", write.call_args.kwargs)

    def test_app_token_only_authenticates_the_merge_request(self):
        with patch.dict(os.environ, GH_TOKEN="read-only"), patch.object(policy.subprocess, "run") as run:
            run.return_value.returncode = 0
            run.return_value.stdout = "{}"
            policy.api("pulls/107/merge", {"sha": HEAD}, method="PUT", token="app-token")
            self.assertEqual(run.call_args.kwargs["env"]["GH_TOKEN"], "app-token")
            self.assertNotIn("app-token", run.call_args.args[0])
            policy.get("pulls/107")
            self.assertIsNone(run.call_args.kwargs.get("env"))
            self.assertEqual(os.environ["GH_TOKEN"], "read-only")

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
        pr = pull()
        changed = {**pr, "head": {**pr["head"], "sha": MERGE}, "mergeable": None}
        with patch.object(policy, "get", side_effect=[
                pr, commit(), {"object": {"sha": BASE}}, {"parents": [{"sha": BASE}, {"sha": HEAD}]}, changed]), \
             patch.object(policy, "candidate", return_value=("9.9.3", "9.9.4")), \
             patch.object(policy, "rules_ok", return_value=True), \
             patch.object(policy, "checks", return_value=("d"*64, [(1, 1)])), \
             patch.object(policy, "review_status", return_value="APPROVED"), \
             patch.object(policy, "verify_zip", return_value="d"*64):
            with patch.object(policy, "api") as write:
                self.assertEqual(policy.inspect_pr(107, None, [], merge=True)[0], "WAIT")
                write.assert_not_called()

    def test_squash_only_for_verified_head_after_approval(self):
        pr = pull()
        data = {"pulls/107": pr, "commits/" + HEAD: commit(), "git/ref/heads/development": {"object": {"sha": BASE}},
                "git/commits/" + MERGE: {"parents": [{"sha": BASE}, {"sha": HEAD}]}}
        with patch.object(policy, "get", side_effect=data.__getitem__), \
             patch.object(policy, "candidate", return_value=("9.9.3", "9.9.4")), \
             patch.object(policy, "review_status", return_value="APPROVED") as review, \
             patch.object(policy, "checks", return_value=("d"*64, [(1, 1)])) as checks, \
             patch.object(policy, "rules_ok", return_value=True) as rules, \
             patch.object(policy, "verify_zip", return_value="d"*64) as verify, \
             patch.object(policy, "api", return_value={"merged": True, "sha": MERGE}) as write:
            for state in ("REVIEW_REQUIRED", "CHANGES_REQUESTED", "UNRESOLVED", "STALE", None):
                review.return_value = state
                self.assertNotEqual(policy.inspect_pr(107, None, [], merge=True)[0], "MERGED")
            review.return_value = "APPROVED"
            for field, value in (("mergeable_state", "blocked"), ("labels", [{"name": "do-not-merge"}])):
                with patch.dict(pr, {field: value}):
                    self.assertNotEqual(policy.inspect_pr(107, None, [], merge=True)[0], "MERGED")
            for mock, values in ((rules, [True, False]), (checks, [("d"*64, []), None]),
                                 (review, ["APPROVED", "REVIEW_REQUIRED"]), (verify, ["e"*64])):
                mock.side_effect = values
                self.assertNotEqual(policy.inspect_pr(107, None, [], merge=True)[0], "MERGED")
                mock.side_effect = None
            write.assert_not_called()
            self.assertEqual(policy.inspect_pr(107, None, [], merge=True)[0], "MERGED")
            write.assert_called_once_with(f"repos/{policy.REPO}/pulls/107/merge",
                                          {"sha": HEAD, "merge_method": "squash"}, method="PUT")
            write.reset_mock()
            # 새 승인이 있어도 그 사이 기준 브랜치가 전진하면 이전 CI를 재사용할 수 없다.
            data["git/ref/heads/development"]["object"]["sha"] = MERGE
            self.assertEqual(policy.inspect_pr(107, None, [], merge=True)[0], "WAIT")
            write.assert_not_called()

    def test_scheduled_run_skips_blocked_pr_before_loading_files(self):
        pr = {**pull(), "mergeable_state": "blocked"}
        with patch.object(policy, "get", return_value=pr) as read, patch.object(policy, "api") as write:
            self.assertEqual(policy.inspect_pr(107, None, [], merge=True)[0], "WAIT")
            read.assert_called_once_with("pulls/107")
            write.assert_not_called()

    def test_schedule_trusts_only_main_and_stops_after_one_merge(self):
        human = {**pull(), "user": {"login": "human"}}
        with patch.object(policy, "api", return_value=[human, pull(), {**pull(), "number": 108}]) as api, \
             patch.object(policy, "inspect_pr", return_value=("MERGED", MERGE)) as inspect, \
             patch.dict(os.environ, GITHUB_EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/main"):
            event = {"repository": REPO}
            self.assertEqual(policy.scheduled(event, [])[0], "MANUAL")
            os.environ["GITHUB_EVENT_NAME"] = "schedule"
            self.assertEqual(policy.scheduled({"repository": {**REPO, "id": 42}}, [])[0], "MANUAL")
            with patch.dict(os.environ, GITHUB_REF="refs/heads/development"):
                self.assertEqual(policy.scheduled(event, [])[0], "MANUAL")
            api.assert_not_called()
            self.assertEqual(policy.scheduled(event, [])[0], "MERGED")
            inspect.assert_called_once_with(107, None, unittest.mock.ANY, merge=True)


if __name__ == "__main__":
    unittest.main()
