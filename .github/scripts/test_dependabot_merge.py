"""Wrapper 패치 이외에는 기존 수동 검토를 유지한다."""

import hashlib
import io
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


if __name__ == "__main__":
    unittest.main()
