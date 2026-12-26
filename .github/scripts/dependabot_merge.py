"""SCRUM-209. 검증된 Dependabot 패치만 전용 앱으로 승인 없이 병합한다."""

import base64
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request

from release import api

REPO = "DodamDodam-Capstone/backend"
REPO_ID = 1340757090
FILE = "gradle/wrapper/gradle-wrapper.properties"
GRADLE = "dependabot/gradle/development/"
PREFIX = GRADLE + "gradle-wrapper-"
ACTIONS = "dependabot/github_actions/development/"
REVIEW_PATHS = ["/" + FILE, "/build.gradle.kts", "/.github/workflows/*.yml", "/.github/workflows/*.yaml"]
VERSION = r"(?:0|[1-9][0-9]{0,3})(?:\.(?:0|[1-9][0-9]{0,3})){2}"
URL = re.compile(rb"^distributionUrl=https\\://services\.gradle\.org/distributions/gradle-("
                 + VERSION.encode() + rb")-bin\.zip$", re.M)
PLUGINS = {
    GRADLE + name + "-": re.compile(rb'^ +id\("' + re.escape(name.encode()) + rb'"\) version "('
                                    + VERSION.encode() + rb')"$', re.M)
    for name in ("org.springframework.boot", "io.spring.dependency-management")
}
SCOPES = (PREFIX, *PLUGINS, ACTIONS)
ACTION = re.compile(rb"^ +(?:- )?uses: (actions/[a-z0-9-]+)@([0-9a-f]{40}) # v(" + VERSION.encode() + rb")$", re.M)


def versions(old, new, pattern=URL):
    match = pattern.search(old)
    target = pattern.search(new)
    if not match or not target or len(pattern.findall(old)) != 1:
        return None
    if pattern is URL:
        # Java Properties의 이스케이프·중복 키·줄 연장은 허용하지 않는다.
        rest = old[:match.start()] + old[match.end():]
        if b"\\" in rest or b"\r" in rest or b"distributionSha256Sum" in rest or b"distributionUrl" in rest:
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
    branch = pr["head"]["ref"]
    return (pr["state"] == "open" and pr["draft"] is False and bot(pr["user"])
            and pr["base"]["ref"] == "development" and branch.startswith(SCOPES)
            and all(side["repo"] and side["repo"]["id"] == REPO_ID
                    and side["repo"]["full_name"] == REPO for side in (pr["base"], pr["head"]))
            and pr["commits"] == 1 and (pr["changed_files"] == 1 or branch.startswith(ACTIONS))
            and pr["auto_merge"] is None
            and all(label["name"].lower() != "do-not-merge" for label in pr["labels"]))


def signed(commit):
    signature = commit["commit"]["verification"]
    signer = commit["committer"]
    return (bot(commit["author"]) and signer and signer["login"] == "web-flow"
            and signer["id"] == 19864447 and len(commit["parents"]) == 1
            and signature["verified"] is True and signature["reason"] == "valid")


def modified_files(base, head):
    def files(tree):
        return {f["path"]: (f["type"], f["mode"], f["sha"])
                for f in tree["tree"] if f["type"] != "tree"}

    if base["truncated"] is not False or head["truncated"] is not False:
        return {}
    a, b = files(base), files(head)
    if a.keys() != b.keys():
        return {}
    changes = {}
    for path, old in a.items():
        new = b[path]
        if old != new:
            if old[:2] != ("blob", "100644") or old[:2] != new[:2]:
                return {}
            changes[path] = old[2], new[2]
    return changes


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


WORKFLOWS = {
    339494239: (".github/workflows/ci.yml", "backend-quality"),
    339494242: (".github/workflows/pr-title.yml", "gitmoji-conventional-title"),
    339588446: (".github/workflows/jira-key.yml", "jira-issue-key"),
}
REVIEWS = """query($n:Int!, $cursor:String) {
  repository(owner:"DodamDodam-Capstone", name:"backend") {
    pullRequest(number:$n) {
      headRefOid baseRefOid reviewDecision
      latestOpinionatedReviews(first:100) {
        nodes { state author { __typename } authorAssociation commit { oid } }
        pageInfo { hasNextPage }
      }
      reviewThreads(first:100, after:$cursor) {
        nodes { isResolved } pageInfo { hasNextPage endCursor }
      }
    }
  }
}"""


def get(path):
    return api(f"repos/{REPO}/{path}")


def action_versions(branch, files):
    # checkout처럼 여러 워크플로에 쓰인 액션도 동일한 한 쌍의 핀만 바뀌어야 한다.
    changes = set()
    for path, (old, new) in files.items():
        if not re.fullmatch(r"\.github/workflows/[\w-]+\.ya?ml", path):
            return None
        left, right = old.split(b"\n"), new.split(b"\n")
        if len(left) != len(right):
            return None
        for a, b in zip(left, right):
            if a == b:
                continue
            x, y = ACTION.fullmatch(a), ACTION.fullmatch(b)
            if not x or not y or a[:x.start(2)] != b[:y.start(2)]:
                return None
            changes.add((x[1], x[2], y[2], x[3], y[3]))
    if len(changes) != 1:
        return None
    action, old_sha, new_sha, before, after = (s.decode() for s in changes.pop())
    x, y = [tuple(map(int, v.split("."))) for v in (before, after)]
    if x[0] != y[0] or x >= y or old_sha == new_sha or branch != ACTIONS + action + "-" + after:
        return None
    for tag, sha in ((before, old_sha), (after, new_sha)):
        if api(f"repos/{action}/commits/v{tag}")["sha"] != sha:
            return None
    return before, after


def classify(branch, files):
    if branch.startswith(ACTIONS):
        return action_versions(branch, files)
    prefix = branch[:branch.rfind("-") + 1]
    path, pattern = (FILE, URL) if prefix == PREFIX else ("build.gradle.kts", PLUGINS.get(prefix))
    if not pattern or set(files) != {path}:
        return None
    change = versions(*files[path], pattern)
    return change if change and branch == prefix + change[1] else None


def candidate(pr):
    trees = [get(f"git/trees/{pr[side]['sha']}?recursive=1") for side in ("base", "head")]
    changes = modified_files(*trees)
    if not changes or len(changes) != pr["changed_files"]:
        return None

    def source(sha):
        blob = get(f"git/blobs/{sha}")
        raw = base64.b64decode(blob["content"].replace("\n", ""), validate=True)
        if blob["sha"] != sha or len(raw) != blob["size"] or len(raw) > 65536:
            raise ValueError("blob")
        return raw

    return classify(pr["head"]["ref"], {p: (source(a), source(b)) for p, (a, b) in changes.items()})


def rules_ok():
    rules = {(r["ruleset_id"], r["type"]): r.get("parameters") for r in get("rules/branches/development")}
    approval = rules.get((21153778, "pull_request"))
    guard = rules.get((30548775, "pull_request"))
    checks = rules.get((30548775, "required_status_checks"))
    if not approval or not guard or not checks:
        return False

    def team_paths(rule_id):
        settings = rules.get((rule_id, "pull_request")) or {}
        return next((t["file_patterns"] for t in settings.get("required_reviewers", [])
                     if t["reviewer"] == {"type": "Team", "id": 19194935} and t["minimum_approvals"] == 1), [])

    # 일반 팀 규칙은 그대로 유지한다. 앱도 의존성 파일 밖의 보호 경로를 건너뛸 수 없다.
    shared = ["/gradle*", "/*.gradle.kts", "/.github/**"]
    original, other = team_paths(27601021), team_paths(30548775)
    selective = shared + ["!/gradle/", "/gradle/**", "!/gradle/wrapper/", "/gradle/wrapper/**",
                          "!/.github/workflows/", "/.github/workflows/**"] + ["!" + path for path in REVIEW_PATHS]
    protections = ("deletion", "non_fast_forward", "required_linear_history")
    return (len(original) == 15 and not any(p.startswith("!") for p in original)
            and set(shared) <= set(original) and other == [p for p in original if p not in shared]
            and team_paths(30548960) == selective
            and all((30548775, name) in rules for name in protections)
            and guard["allowed_merge_methods"] == approval["allowed_merge_methods"] == ["squash"]
            and approval["required_approving_review_count"] == 1 and approval["require_last_push_approval"]
            and approval["dismiss_stale_reviews_on_push"] and guard["required_review_thread_resolution"]
            and checks["strict_required_status_checks_policy"]
            and {c["context"] for c in checks["required_status_checks"]} == {job for _, job in WORKFLOWS.values()}
            and all(c.get("integration_id") is None for c in checks["required_status_checks"]))


def review_status(pr):
    cursor = None
    while True:
        result = api("graphql", {"query": REVIEWS, "variables": {"n": pr["number"], "cursor": cursor}})
        if result.get("errors"):
            raise ValueError("reviews")
        current = result["data"]["repository"]["pullRequest"]
        if current["headRefOid"] != pr["head"]["sha"] or current["baseRefOid"] != pr["base"]["sha"]:
            return "STALE"
        reviews = current["latestOpinionatedReviews"]
        if reviews["pageInfo"]["hasNextPage"]:
            return "INCOMPLETE"
        if current["reviewDecision"] == "CHANGES_REQUESTED" or any(
                r["state"] == "CHANGES_REQUESTED" for r in reviews["nodes"]):
            return "CHANGES_REQUESTED"
        threads = current["reviewThreads"]
        if any(t["isResolved"] is not True for t in threads["nodes"]):
            return "UNRESOLVED"
        if not threads["pageInfo"]["hasNextPage"]:
            # ruleset만 적용된 저장소에서는 reviewDecision이 null일 수 있다.
            if current["reviewDecision"] == "REVIEW_REQUIRED":
                return "REVIEW_REQUIRED"
            if current["reviewDecision"] not in (None, "APPROVED"):
                return "INCOMPLETE"
            if any(r["state"] == "APPROVED" and r["author"] and r["author"]["__typename"] == "User"
                   and r["authorAssociation"] in ("MEMBER", "OWNER", "COLLABORATOR")
                   and r["commit"] and r["commit"]["oid"] == pr["head"]["sha"] for r in reviews["nodes"]):
                return "APPROVED"
            return "REVIEW_REQUIRED"
        cursor = threads["pageInfo"]["endCursor"]
        if not cursor:
            raise ValueError("cursor")


def matches(run, pr):
    links = run["pull_requests"]
    return (run["event"] == "pull_request" and run["workflow_id"] in WORKFLOWS
            and run["path"] == WORKFLOWS[run["workflow_id"]][0]
            and run["repository"]["id"] == run["head_repository"]["id"] == REPO_ID
            and run["head_sha"] == pr["head"]["sha"] and len(links) == 1
            and links[0]["number"] == pr["number"]
            and all(links[0][side]["repo"]["id"] == REPO_ID and links[0][side]["sha"] == pr[side]["sha"]
                    for side in ("head", "base")))


def evidence(run, pr):
    if not matches(run, pr) or run["status"] != "completed" or run["conclusion"] != "success":
        return None
    name = WORKFLOWS[run["workflow_id"]][1]
    page = get(f"actions/runs/{run['id']}/attempts/{run['run_attempt']}/jobs?per_page=100")
    jobs = [job for job in page["jobs"] if job["name"] == name]
    if page["total_count"] != len(page["jobs"]) or len(jobs) != 1:
        return None
    job = jobs[0]
    check = get(f"check-runs/{job['id']}")
    if (job["run_id"] != run["id"] or job["run_attempt"] != run["run_attempt"]
            or check["app"]["id"] != 15368 or check["app"]["slug"] != "github-actions"
            or check["name"] != name or job["head_sha"] != run["head_sha"] or check["head_sha"] != run["head_sha"]
            or check["conclusion"] != "success" or job["conclusion"] != "success"):
        return None
    # check run의 head SHA와 checkout이 테스트한 임시 병합 SHA는 서로 다르다.
    passed = {s["name"] for s in job["steps"] if s["conclusion"] == "success"}
    marker = f"PR evidence {pr['number']} {pr['base']['sha']} {pr['head']['sha']} {pr['merge_commit_sha']}"
    if marker not in passed:
        return None
    if name != "backend-quality":
        return True
    if "Gradle checks" not in passed:
        return None
    if not pr["head"]["ref"].startswith(PREFIX):
        return True
    hashes = [s.split()[-1] for s in passed if re.fullmatch("Gradle SHA-256 [0-9a-f]{64}", s)]
    return hashes[0] if len(hashes) == 1 else None


def checks(pr, trigger, notes):
    page = get(f"actions/runs?event=pull_request&head_sha={pr['head']['sha']}&per_page=100")
    runs = page["workflow_runs"]
    if page["total_count"] != len(runs):
        return None
    digest = None
    attempts = []
    for wid, (_, job) in WORKFLOWS.items():
        latest = max((r for r in runs if r["workflow_id"] == wid),
                     key=lambda r: (r["run_number"], r["run_attempt"]), default=None)
        if not latest:
            return None
        attempts.append((latest["id"], latest["run_attempt"]))
        url = f"https://github.com/{REPO}/actions/runs/{latest['id']}/attempts/{latest['run_attempt']}"
        notes.append(f"[{job}]({url})")
        if trigger and wid == trigger["workflow_id"] and any(
                latest[k] != trigger[k] for k in ("id", "run_attempt", "conclusion")):
            return None
        proof = evidence(latest, pr)
        if not proof:
            return None
        if job == "backend-quality":
            digest = proof
    return digest, attempts


def inspect_pr(number, trigger, notes, *, merge=False, patch_only=False):
    pr = get(f"pulls/{number}")
    base, head = pr["base"]["sha"], pr["head"]["sha"]
    notes.append(f"[#{number}](https://github.com/{REPO}/pull/{number}) head={head} base={base}")
    if pr["number"] != number or not in_scope(pr):
        return "MANUAL", "scope"
    if trigger and not matches(trigger, pr):
        return "WAIT", "stale-event"
    if patch_only and (not trigger or trigger["head_branch"] != pr["head"]["ref"]):
        return "MANUAL", "event-branch"
    # 승인 대기로 blocked인 경우에도 다른 보호 조건은 GitHub가 병합 시 강제한다.
    allowed = ("clean", "blocked") if patch_only else ("clean",)
    # 예약 실행은 차단된 PR의 모든 파일과 검사 기록을 매번 내려받지 않는다.
    if merge and pr["mergeable_state"] not in allowed:
        return "WAIT", "branch-protection"
    commit = get(f"commits/{head}")
    if commit["sha"] != head or not signed(commit):
        return "MANUAL", "origin"
    if (commit["parents"][0]["sha"] != base or get("git/ref/heads/development")["object"]["sha"] != base
            or pr["mergeable"] is not True or not pr["merge_commit_sha"]):
        return "WAIT", "base-or-conflict"
    parents = get(f"git/commits/{pr['merge_commit_sha']}")["parents"]
    if [p["sha"] for p in parents] != [base, head]:
        return "WAIT", "merge-parents"
    change = candidate(pr)
    if not change:
        return "MANUAL", "diff"
    notes.append(f"CANDIDATE {change[0]} → {change[1]}")
    # 공식 액션의 마이너 업데이트는 여전히 사람 승인이 필요하다.
    if patch_only and change[0].rsplit(".", 1)[0] != change[1].rsplit(".", 1)[0]:
        return "MANUAL", "approval-required"
    if not rules_ok():
        return "MANUAL", "rules"
    verified = checks(pr, trigger, notes)
    if not verified:
        return "WAIT", "checks"
    review = review_status(pr)
    if review in ("CHANGES_REQUESTED", "UNRESOLVED", "INCOMPLETE"):
        return "MANUAL", review
    approved = review == "APPROVED" or (patch_only and review == "REVIEW_REQUIRED")
    if not approved or pr["mergeable_state"] not in allowed:
        return "WAIT", "review-or-branch-protection"
    if pr["head"]["ref"].startswith(PREFIX) and verify_zip(change[1]) != verified[0]:
        return "MANUAL", "checksum"
    # ZIP을 받는 동안 같은 커밋의 CI 재시도나 리뷰 변경이 발생할 수 있다.
    if checks(pr, trigger, []) != verified or review_status(pr) != review or not rules_ok():
        return "WAIT", "changed-evidence"
    current = get(f"pulls/{number}")
    if (not in_scope(current) or current["mergeable"] is not True or current["head"]["ref"] != pr["head"]["ref"]
            or current["head"]["sha"] != head or current["base"]["sha"] != base
            or current["merge_commit_sha"] != pr["merge_commit_sha"] or current["mergeable_state"] not in allowed
            or get("git/ref/heads/development")["object"]["sha"] != base):
        return "WAIT", "changed"
    if not merge:
        return ("READY", "verified-patch") if patch_only else ("ELIGIBLE", "observe-only")
    auth = {}
    if patch_only:
        token = os.environ.get("DEPENDABOT_PATCH_TOKEN")
        if not token:
            return "MANUAL", "missing-app-token"
        auth["token"] = token
    # 승인 전 예약을 남기지 않고 검사한 head에만 서버의 보호 규칙을 적용한다.
    result = api(f"repos/{REPO}/pulls/{number}/merge", {"sha": head, "merge_method": "squash"}, method="PUT", **auth)
    if result["merged"] is not True:
        raise ValueError("merge")
    return "MERGED", result["sha"]


def prepare(pr):
    # 품질 job의 작업 사본에만 체크섬을 넣어 캐시된 배포본 재사용을 피한다.
    if not bot(pr["user"]) or not pr["head"]["ref"].startswith(PREFIX):
        return
    base, head = pr["base"]["sha"], pr["head"]["sha"]
    paths = subprocess.check_output(["git", "diff", "--name-only", "--no-renames", base, head])
    path = Path(FILE)
    if paths != (FILE + "\n").encode() or path.is_symlink() or not path.is_file():
        return
    old = subprocess.check_output(["git", "show", f"{base}:{FILE}"])
    new = path.read_bytes()
    change = versions(old, new)
    if not change or pr["head"]["ref"] != PREFIX + change[1]:
        return
    digest = checksum(change[1])
    home = tempfile.mkdtemp(dir=os.environ["RUNNER_TEMP"])
    with open(os.environ["GITHUB_ENV"], "a") as env:
        print(f"GRADLE_USER_HOME={home}", file=env)
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(f"digest={digest}", file=output)
    path.write_bytes(new + f"\ndistributionSha256Sum={digest}\n".encode())


def observe(event, notes, *, immediate=False):
    if event["repository"]["id"] != REPO_ID or event["repository"]["full_name"] != REPO:
        return "MANUAL", "repository"
    run = event.get("workflow_run")
    if run is None:
        number = int(event["inputs"]["pr"])
    else:
        if run["event"] != "pull_request" or len(run["pull_requests"]) != 1:
            return "MANUAL", "unlinked"
        number = run["pull_requests"][0]["number"]
    if not isinstance(number, int) or number < 1:
        return "MANUAL", "number"
    patch_only = bool(run and os.environ.get("GITHUB_EVENT_NAME") == "workflow_run"
                      and os.environ.get("GITHUB_REF") == "refs/heads/main"
                      and os.environ.get("DEPENDABOT_PATCH_CLIENT_ID")
                      and run["status"] == "completed" and run["conclusion"] == "success"
                      and run["head_branch"].startswith(SCOPES))
    if immediate and not patch_only:
        return "MANUAL", "untrusted-event"
    return inspect_pr(number, run, notes, merge=immediate, patch_only=patch_only)


def scheduled(event, notes):
    if (os.environ["GITHUB_EVENT_NAME"] != "schedule" or os.environ["GITHUB_REF"] != "refs/heads/main"
            or event["repository"]["id"] != REPO_ID or event["repository"]["full_name"] != REPO):
        return "MANUAL", "untrusted-event"
    pulls = api(f"repos/{REPO}/pulls?state=open&base=development&per_page=100", paginate=True)
    for pr in pulls:
        if not bot(pr["user"]) or not pr["head"]["ref"].startswith(SCOPES):
            continue
        verdict, reason = inspect_pr(pr["number"], None, notes, merge=True)
        # 첫 병합으로 development가 바뀌면 다른 PR의 검증 기준도 달라진다.
        if verdict == "MERGED":
            return verdict, reason
        notes.append(f"**{verdict}** · {reason}")
    return "WAIT", "no-eligible-pr"


if __name__ == "__main__":
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    if sys.argv[1:] == ["prepare"]:
        prepare(event["pull_request"])
    elif sys.argv[1:] in (["observe"], ["merge"], ["patch"]):
        notes = [f"{sys.argv[1]} · {datetime.now(timezone.utc).isoformat()}"]
        failed = False
        try:
            if sys.argv[1] == "merge":
                verdict, reason = scheduled(event, notes)
            else:
                verdict, reason = observe(event, notes, immediate=sys.argv[1] == "patch")
            if verdict == "READY" and "GITHUB_OUTPUT" in os.environ:
                with open(os.environ["GITHUB_OUTPUT"], "a") as output:
                    print("ready=true", file=output)
        except (KeyError, ValueError, TypeError, RuntimeError, OSError, subprocess.SubprocessError) as error:
            # API 오류 본문이나 서명 정보를 요약에 노출하지 않는다.
            failed = True
            verdict, reason = "MANUAL", f"error ({type(error).__name__})"
        notes.append(f"**{verdict}** · {reason}")
        print("\n".join(notes))
        if "GITHUB_STEP_SUMMARY" in os.environ:
            with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
                print("\n\n".join(notes), file=summary)
        if failed:
            raise SystemExit(1)
    else:
        raise SystemExit("expected prepare, observe, merge or patch")
