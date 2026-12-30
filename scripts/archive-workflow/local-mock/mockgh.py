#!/usr/bin/env python3
"""Tiny mock of the gh CLI subset used by savesync-archive.yml (local dry-run only)."""
import hashlib, json, os, subprocess, sys

STATE = os.environ["MOCK_STATE"]
REMOTE = os.environ["MOCK_REMOTE"]
REPO = os.environ.get("MOCK_REPO", "Mr-J-D-J/Structure-1")
REL_FILE = os.path.join(STATE, "releases.json")
CTR_FILE = os.path.join(STATE, "counter.txt")


def load():
    if os.path.exists(REL_FILE):
        return json.load(open(REL_FILE, encoding="utf-8"))
    return []


def save(rels):
    json.dump(rels, open(REL_FILE, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


def die(msg, code=1):
    sys.stderr.write("mock-gh error: " + msg + "\n")
    sys.exit(code)


def git(*args):
    return subprocess.run(["git", "--git-dir", REMOTE] + list(args), capture_output=True, text=True)


def asset_digest(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return "sha256:" + h.hexdigest()


def pub(r):
    out = dict(r)
    out.pop("body_path", None)
    return out


def handle_api(args):
    method = "GET"
    slurp = False
    paginate = False
    fields = {}
    endpoint = None
    input_file = None
    i = 0
    while i < len(args):
        a = args[i]
        if a in ("--method", "-X"):
            method = args[i + 1]; i += 2
        elif a == "--slurp":
            slurp = True; i += 1
        elif a == "--paginate":
            paginate = True; i += 1
        elif a in ("-F", "-f", "--field", "--raw-field"):
            k, v = args[i + 1].split("=", 1); fields[k] = v; i += 2
        elif a == "--input":
            input_file = args[i + 1]; i += 2
        elif a.startswith("--method="):
            method = a.split("=", 1)[1]; i += 1
        elif a.startswith("-"):
            i += 1
        else:
            endpoint = a; i += 1
    if endpoint is None:
        die("no endpoint")
    endpoint = endpoint.lstrip("/")
    body = None
    if input_file:
        raw = open(input_file, encoding="utf-8").read()
        try:
            body = json.loads(raw)
        except Exception:
            body = raw
    rels = load()
    # POST git/refs  (create tag ref)
    if method == "POST" and endpoint == f"repos/{REPO}/git/refs":
        ref = fields.get("ref"); sha = fields.get("sha")
        if not ref or not sha:
            die("ref and sha required")
        g = git("update-ref", ref, sha)
        if g.returncode != 0:
            die("HTTP 422: reference already exists or bad sha: " + g.stderr)
        print(json.dumps({"ref": ref, "object": {"sha": sha, "type": "commit"}}))
        return
    # POST releases  (JSON body; draft=true allowed)
    if method == "POST" and endpoint == f"repos/{REPO}/releases":
        if not isinstance(body, dict):
            die("release create: JSON body required")
        tag = body.get("tag_name")
        target = body.get("target_commitish")
        draft = bool(body.get("draft", False))
        if not tag:
            die("tag_name required")
        if any(r["tag_name"] == tag for r in rels):
            die("HTTP 422: already_exists")
        ctr = int(open(CTR_FILE).read()) if os.path.exists(CTR_FILE) else 0
        ctr += 1
        open(CTR_FILE, "w").write(str(ctr))
        rid = 1000 + ctr
        r = {"id": rid, "tag_name": tag, "name": body.get("name", tag), "draft": draft,
             "prerelease": bool(body.get("prerelease", False)), "target_commitish": target,
             "assets": [], "body": body.get("body", ""),
             "html_url": (f"https://github.com/{REPO}/releases/tag/untagged-{rid:012x}" if draft
                          else f"https://github.com/{REPO}/releases/tag/{tag}"),
             "upload_url": f"https://uploads.github.com/repos/{REPO}/releases/{rid}/assets{{?name,label}}",
             "created_at": "2026-12-30T12:00:00Z"}
        rels.append(r)
        save(rels)
        print(json.dumps(pub(r), ensure_ascii=False))
        return
    # GET releases list
    if method == "GET" and endpoint.startswith(f"repos/{REPO}/releases"):
        rest = endpoint[len(f"repos/{REPO}/releases"):]
        if rest == "" or rest.startswith("?"):
            payload = [pub(r) for r in rels]
            print(json.dumps([payload] if slurp else payload, ensure_ascii=False))
            return
        if rest.startswith("/tags/"):
            tag = rest[len("/tags/"):].split("?")[0]
            m = [r for r in rels if r["tag_name"] == tag]
            if not m:
                die("HTTP 404: Not Found")
            print(json.dumps(pub(m[-1]), ensure_ascii=False))
            return
        if rest.startswith("/") and "/assets" in rest:
            rid = int(rest[1:].split("/")[0])
            m = [r for r in rels if r["id"] == rid]
            if not m:
                die("HTTP 404: Not Found")
            assets = [dict(a) for a in m[-1].get("assets", [])]
            if os.environ.get("MOCK_CORRUPT_ASSETS") == "1" or (
                    os.environ.get("MOCK_CORRUPT_AFTER_PUBLISH") == "1" and not m[-1].get("draft", True)):
                for a in assets:
                    a["size"] = a["size"] + 1
            print(json.dumps([assets] if slurp else assets, ensure_ascii=False))
            return
        die("unhandled releases endpoint: " + endpoint)
    if method == "PATCH" and endpoint.startswith(f"repos/{REPO}/releases/"):
        rid = int(endpoint.split("/")[-1])
        if os.environ.get("MOCK_FAIL_PATCH") == "1":
            die("HTTP 500: simulated PATCH failure")
        m = [r for r in rels if r["id"] == rid]
        if not m:
            die("HTTP 404: Not Found")
        r = m[-1]
        if fields.get("draft") == "false":
            r["draft"] = False
            g = git("update-ref", "refs/tags/" + r["tag_name"], r["target_commitish"])
            if g.returncode != 0:
                die("tag create failed: " + g.stderr)
        save(rels)
        print(json.dumps(pub(r), ensure_ascii=False))
        return
    if method == "DELETE" and endpoint.startswith(f"repos/{REPO}/releases/"):
        rid = int(endpoint.split("/")[-1])
        m = [r for r in rels if r["id"] == rid]
        if not m:
            die("HTTP 404: Not Found")
        rels = [r for r in rels if r["id"] != rid]
        save(rels)
        print("{}")
        return
    if method == "DELETE" and endpoint.startswith(f"repos/{REPO}/git/refs/tags/"):
        tag = endpoint[len(f"repos/{REPO}/git/refs/tags/"):]
        g = git("update-ref", "-d", "refs/tags/" + tag)
        if g.returncode != 0:
            die("tag delete failed: " + g.stderr)
        print("{}")
        return
    die("unhandled api: %s %s" % (method, endpoint))


def handle_release(args):
    sub = args[0]
    rest = args[1:]
    rels = load()
    if sub == "create":
        tag = rest[0]
        target = None; title = None; notes_file = None; draft = False
        i = 1
        while i < len(rest):
            a = rest[i]
            if a == "--repo": i += 2
            elif a == "--target": target = rest[i + 1]; i += 2
            elif a == "--title": title = rest[i + 1]; i += 2
            elif a == "--notes-file": notes_file = rest[i + 1]; i += 2
            elif a == "--draft": draft = True; i += 1
            else: die("unknown release create arg: " + a)
        if any(r["tag_name"] == tag for r in rels):
            die("HTTP 422: already_exists")
        if any(r["tag_name"] == tag for r in rels):
            die("duplicate")
        ctr = int(open(CTR_FILE).read()) if os.path.exists(CTR_FILE) else 0
        ctr += 1
        open(CTR_FILE, "w").write(str(ctr))
        r = {"id": 1000 + ctr, "tag_name": tag, "name": title, "draft": draft,
             "prerelease": False, "target_commitish": target, "assets": [],
             "html_url": f"https://github.com/{REPO}/releases/tag/{tag}",
             "created_at": "2026-12-30T12:00:00Z", "published_at": None,
             "notes_file": notes_file, "notes": open(notes_file, encoding="utf-8").read() if notes_file else ""}
        rels.append(r)
        save(rels)
        print(r["html_url"])
        return
    if sub == "upload":
        tag = rest[0]
        files = []; i = 1
        while i < len(rest):
            if rest[i] == "--repo": i += 2
            else:
                files.append(rest[i]); i += 1
        m = [r for r in rels if r["tag_name"] == tag]
        if not m:
            die("release not found for upload: " + tag)
        r = m[-1]
        fail_after = os.environ.get("MOCK_FAIL_UPLOAD_AFTER")
        for f in files:
            if fail_after is not None and len(r["assets"]) >= int(fail_after):
                die("HTTP 502: simulated upload failure at " + os.path.basename(f))
            name = os.path.basename(f)
            a = {"name": name, "size": os.path.getsize(f), "state": "uploaded",
                 "digest": asset_digest(f), "content_type": "application/octet-stream"}
            r["assets"].append(a)
            save(rels)
            print(f"uploaded {name}")
        return
    die("unhandled release subcommand: " + sub)


def main():
    args = sys.argv[1:]
    if not args:
        die("no args")
    if args[0] == "release":
        handle_release(args[1:])
    elif args[0] == "api":
        handle_api(args[1:])
    else:
        die("unhandled gh command: " + " ".join(args))


if __name__ == "__main__":
    main()
