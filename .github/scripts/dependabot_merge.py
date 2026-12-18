"""SCRUM-209. 승인·병합 없이 공식 Wrapper 패치의 검증 결과만 기록한다."""

import hashlib
import re
import urllib.request

REPO = "DodamDodam-Capstone/backend"
REPO_ID = 1340757090
FILE = "gradle/wrapper/gradle-wrapper.properties"
PREFIX = "dependabot/gradle/development/gradle-wrapper-"
VERSION = r"(?:0|[1-9][0-9]{0,3})(?:\.(?:0|[1-9][0-9]{0,3})){2}"
URL = re.compile(rb"^distributionUrl=https\\://services\.gradle\.org/distributions/gradle-("
                 + VERSION.encode() + rb")-bin\.zip$", re.M)


def versions(old, new):
    # Java Properties의 이스케이프·중복 키·줄 연장은 허용하지 않는다.
    match = URL.search(old)
    target = URL.search(new)
    if not match or not target or old.count(b"distributionUrl") != 1:
        return None
    rest = old[:match.start()] + old[match.end():]
    if b"\\" in rest or b"\r" in rest or b"distributionSha256Sum" in rest:
        return None
    if old[:match.start(1)] + target[1] + old[match.end(1):] != new:
        return None
    before, after = match[1].decode(), target[1].decode()
    x, z = before.rsplit(".", 1)
    y, next_z = after.rsplit(".", 1)
    if x == y and int(z) < int(next_z):
        return before, after
    return None


def bot(user):
    return (user and user["login"] == "dependabot[bot]" and user["id"] == 49699333
            and user["type"] == "Bot")


def in_scope(pr):
    return (pr["state"] == "open" and pr["draft"] is False and bot(pr["user"])
            and pr["base"]["ref"] == "development" and pr["head"]["ref"].startswith(PREFIX)
            and all(side["repo"] and side["repo"]["id"] == REPO_ID
                    and side["repo"]["full_name"] == REPO for side in (pr["base"], pr["head"]))
            and pr["commits"] == pr["changed_files"] == 1 and pr["auto_merge"] is None
            and all(label["name"].lower() != "do-not-merge" for label in pr["labels"]))


def signed(commit):
    signature = commit["commit"]["verification"]
    signer = commit["committer"]
    return (bot(commit["author"]) and signer and signer["login"] == "web-flow"
            and signer["id"] == 19864447 and len(commit["parents"]) == 1
            and signature["verified"] is True and signature["reason"] == "valid")


def only_wrapper(base, head):
    def files(tree):
        return {f["path"]: (f["type"], f["mode"], f["sha"])
                for f in tree["tree"] if f["type"] != "tree"}

    if base["truncated"] is not False or head["truncated"] is not False:
        return False
    a, b = files(base), files(head)
    old, new = a.pop(FILE, ()), b.pop(FILE, ())
    return a == b and old != new and old[:2] == new[:2] == ("blob", "100644")


class GradleRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # ZIP은 공식 GitHub 릴리스 자산으로 리디렉션된다.
        url = urllib.parse.urlsplit(newurl)
        if url.scheme != "https" or url.netloc not in {
            "services.gradle.org", "downloads.gradle.org", "github.com", "release-assets.githubusercontent.com"
        }:
            raise ValueError("redirect")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def download(version, suffix):
    if not re.fullmatch(VERSION, version):
        raise ValueError("version")
    url = f"https://services.gradle.org/distributions/gradle-{version}-bin.zip{suffix}"
    return urllib.request.build_opener(GradleRedirect()).open(url, timeout=30)


def checksum(version):
    with download(version, ".sha256") as response:
        raw = response.read(67)
    if not re.fullmatch(rb"[0-9a-f]{64}(?:\r?\n)?", raw):
        raise ValueError("checksum")
    return raw.strip().decode()


def verify_zip(version):
    expected = checksum(version)
    digest = hashlib.sha256()
    size = 0
    with download(version, "") as response:
        while chunk := response.read(1024 * 1024):
            size += len(chunk)
            if size > 256 * 1024 * 1024:
                raise ValueError("size")
            digest.update(chunk)
    if not size or digest.hexdigest() != expected:
        raise ValueError("integrity")
    return expected
