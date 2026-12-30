#!/usr/bin/env python3
"""Real-Actions test harness for Structure-1 .github/workflows/savesync-archive.yml.

Reads the fine-grained token from a file (never printed, never put in argv),
injects it into git via GIT_CONFIG_* env and into GitHub API calls via headers.

Subcommands:
  build     build a root commit C_test (tree = main + workflow + seq=archive_seq+1) and push
            it to refs/savesync-archive/test-<id> (does NOT touch main)
  dispatch  workflow_dispatch the workflow on ref=main and poll the run to completion,
            downloading the run logs and extracting SAVESYNC_ARCHIVE_SUMMARY
  verify    verify release, assets, SHA256SUMS, digest, tag->C, main unchanged, notes
  download  download all assets, verify sha256 of each part and of the reassembled zip
  cleanup   delete test release/tag/temp-ref and verify nothing is left + main unchanged
  failure   dispatch an intentionally invalid request and verify run fails with no release/tag
"""
import argparse, hashlib, io, json, os, re, shutil, subprocess, sys, time, urllib.error, urllib.parse, urllib.request, zipfile
from pathlib import Path

HOME = Path(r'D:\savesync-work\real')
TOKEN_FILE = Path(r'E:\save-sync-mod-secrets\github-token.txt')
REPO = 'Mr-J-D-J/Structure-1'
TEMPLATE = Path(r'E:\JavaProjects\save-sync-mod\scripts\archive-workflow\savesync-archive.yml')
GIT = r'D:\git2_54\Git\cmd\git.exe'
if not Path(GIT).exists():
    GIT = 'git'
TOKEN = TOKEN_FILE.read_text(encoding='utf-8-sig').strip()
assert TOKEN and '\n' not in TOKEN
BASIC = 'AUTHORIZATION: basic ' + __import__('base64').b64encode(('x-access-token:' + TOKEN).encode()).decode()


def scrub(s):
    s = s.replace(TOKEN, '***') if TOKEN else s
    s = s.replace(BASIC, 'AUTHORIZATION: basic ***').replace(BASIC.split('basic ')[1], '***')
    return s


def rmtree(p):
    import stat
    def onerr(func, path, exc):
        try:
            os.chmod(path, stat.S_IWRITE | stat.S_IREAD)
            func(path)
        except Exception:
            pass
    if os.path.exists(p):
        shutil.rmtree(p, onerror=onerr)


def log(*a):
    print(*[scrub(str(x)) for x in a], flush=True)


def git_env():
    env = os.environ.copy()
    env['GIT_CONFIG_COUNT'] = '1'
    env['GIT_CONFIG_KEY_0'] = 'http.https://github.com/.extraHeader'
    env['GIT_CONFIG_VALUE_0'] = BASIC
    env['GIT_TERMINAL_PROMPT'] = '0'
    return env


def git(*args, cwd=None, check=True, input=None, timeout=600):
    cmd = [GIT, '-c', 'user.name=SaveSync', '-c', 'user.email=savesync@localhost', '-c', 'credential.helper='] + list(args)
    r = subprocess.run(cmd, cwd=cwd, env=git_env(), input=input, capture_output=True, text=True,
                       encoding='utf-8', errors='replace', timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError('git %s failed rc=%s\n%s\n%s' % (' '.join(args[:4]), r.returncode, scrub(r.stdout[-1500:]), scrub(r.stderr[-1500:])))
    return r


def api(method, path, body=None, raw=False, timeout=90, ok=(200, 201, 204, 302)):
    url = path if path.startswith('http') else 'https://api.github.com' + path
    data = None
    headers = {'Authorization': 'Bearer ' + TOKEN, 'Accept': 'application/vnd.github+json',
               'X-GitHub-Api-Version': '2022-11-28', 'User-Agent': 'savesync-workflow-h-real-test'}
    if body is not None:
        data = json.dumps(body).encode('utf-8')
        headers['Content-Type'] = 'application/json'
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            content = resp.read()
            if raw:
                return resp.status, content
            return resp.status, (json.loads(content.decode('utf-8')) if content else None)
    except urllib.error.HTTPError as e:
        content = e.read()
        if e.code in ok:
            return e.code, (content if raw else (json.loads(content.decode('utf-8')) if content else None))
        raise RuntimeError('API %s %s -> HTTP %s: %s' % (method, path, e.code, scrub(content.decode('utf-8', 'replace'))[:800]))


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        new = super().redirect_request(req, fp, code, msg, headers, newurl)
        if new is not None and urllib.parse.urlparse(newurl).hostname != urllib.parse.urlparse(req.full_url).hostname:
            new.remove_header('Authorization')
        return new


OPENER = urllib.request.build_opener(NoRedirect)


def download_asset(asset_id, dest, accept='application/octet-stream'):
    """Download a release asset (follows the S3 redirect without forwarding the token)."""
    url = 'https://api.github.com/repos/%s/releases/assets/%s' % (REPO, asset_id)
    req = urllib.request.Request(url, headers={'Authorization': 'Bearer ' + TOKEN, 'Accept': accept,
                                               'User-Agent': 'savesync-workflow-h-real-test'})
    with OPENER.open(req, timeout=300) as resp, open(dest, 'wb') as fh:
        h = hashlib.sha256()
        n = 0
        while True:
            chunk = resp.read(1 << 20)
            if not chunk:
                break
            fh.write(chunk)
            h.update(chunk)
            n += len(chunk)
    return n, h.hexdigest()


def state_path(name):
    return HOME / ('state-%s.json' % name)


def load_state(name):
    return json.loads(state_path(name).read_text(encoding='utf-8'))


def save_state(name, st):
    state_path(name).write_text(json.dumps(st, ensure_ascii=False, indent=1), encoding='utf-8')


def ev_dir(name):
    d = HOME / 'evidence' / name
    d.mkdir(parents=True, exist_ok=True)
    return d


# ----------------------------------------------------------------------------- build
def cmd_build(a):
    """Build a root commit C_test whose tree = <base-branch> tree + workflow(template) + seq=archive_seq+1."""
    st = {}
    name = a.name
    cdir = HOME / 'repo'
    rmtree(cdir)
    base_branch = a.base_branch
    t0 = time.time()
    if base_branch == 'main':
        log('[build] partial clone (blob:none, depth 1, no checkout) of %s main ...' % REPO)
        git('clone', '--filter=blob:none', '--no-checkout', '--depth', '1', '--branch', 'main',
            'https://github.com/%s.git' % REPO, str(cdir))
    else:
        log('[build] shallow clone (depth 1, no checkout) of %s branch %s ...' % (REPO, base_branch))
        git('clone', '--depth', '1', '--branch', base_branch, '--no-checkout',
            'https://github.com/%s.git' % REPO, str(cdir))
    _, main_ref = api('GET', '/repos/%s/git/ref/heads/main' % REPO)
    main_sha = main_ref['object']['sha']
    base_sha = git('rev-parse', 'HEAD', cwd=cdir).stdout.strip()
    ls_base = git('ls-remote', 'origin', 'refs/heads/%s' % base_branch, cwd=cdir).stdout.split()[0]
    assert base_sha == ls_base, (base_sha, ls_base)
    log('[build] base_branch=%s base_sha=%s main=%s (clone %.1fs)' % (base_branch, base_sha, main_sha, time.time() - t0))
    tree_list = git('ls-tree', '-r', '--name-only', 'HEAD', cwd=cdir).stdout.splitlines()
    log('[build] base tree files=%d' % len(tree_list))
    # base branch must carry the latest workflow (byte-identical to template) and seq=0
    wf_blob_base = git('rev-parse', 'HEAD:.github/workflows/savesync-archive.yml', cwd=cdir).stdout.strip()
    tmpl_blob = git('hash-object', '-w', str(TEMPLATE), cwd=cdir).stdout.strip()
    seq_base = git('cat-file', '-p', 'HEAD:savesync-archive-seq.txt', cwd=cdir).stdout.strip()
    log('[build] base workflow blob=%s template blob=%s match=%s; base seq=%r' % (wf_blob_base, tmpl_blob, wf_blob_base == tmpl_blob, seq_base))
    assert wf_blob_base == tmpl_blob, 'base branch workflow differs from local template -- install follow-up first'
    assert seq_base == '0', 'base branch seq != 0'

    # Build C: index from base tree, replace seq with seq+1 (blob written locally)
    seq = a.seq
    idx = HOME / 'tmp-index'
    if idx.exists():
        os.remove(idx)
    ienv = git_env()
    ienv['GIT_INDEX_FILE'] = str(idx)

    def igit(*args, input=None):
        r = subprocess.run([GIT] + list(args), cwd=cdir, env=ienv, input=input, capture_output=True, text=True, encoding='utf-8', errors='replace')
        if r.returncode != 0:
            raise RuntimeError('index git %s failed: %s' % (args, scrub(r.stderr)))
        return r

    igit('read-tree', 'HEAD')
    seq_tmp = HOME / 'tmp-seq.txt'
    seq_tmp.write_bytes((str(seq + 1) + '\n').encode('ascii'))
    seq_blob = git('hash-object', '-w', str(seq_tmp), cwd=cdir).stdout.strip()
    igit('update-index', '--add', '--cacheinfo', '100644,%s,savesync-archive-seq.txt' % seq_blob)
    # also write the template workflow blob explicitly (should be identical to base's)
    igit('update-index', '--add', '--cacheinfo', '100644,%s,.github/workflows/savesync-archive.yml' % tmpl_blob)
    tree = igit('write-tree').stdout.strip()
    c = git('commit-tree', tree, '-m', 'SaveSync archive snapshot test %s' % name, cwd=cdir).stdout.strip()
    c_parents = git('rev-list', '--parents', '-n', '1', c, cwd=cdir).stdout.strip().split()
    assert len(c_parents) == 1, c_parents
    log('[build] C=%s tree=%s root_commit=True' % (c, tree))
    import uuid
    run_id = a.run_id or str(uuid.uuid4())
    tag = a.tag or ('test-%s-%d-%s-SaveSync-%s' % (name, seq, c, time.strftime('%Y-%m-%d-%H.%M')))
    assert len(tag) < 100, len(tag)
    _, _branches = api('GET', '/repos/%s/branches?per_page=100' % REPO)
    branches_before = {b['name']: b['commit']['sha'] for b in _branches}
    st.update(name=name, repo=REPO, main_sha=main_sha, base_branch=base_branch, base_sha=base_sha,
              c_sha=c, tree=tree, archive_seq=seq, branches_before=branches_before,
              source_ref='refs/savesync-archive/test-%s' % name, run_id=run_id, part_mib=a.part_mib,
              requester=a.requester, tag=tag, build_time_utc=time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()))
    log('[build] run_id=%s tag=%s part_mib=%s requester=%r' % (run_id, tag, a.part_mib, a.requester))
    if not a.no_push:
        log('[build] pushing C to %s ...' % st['source_ref'])
        r = git('push', 'origin', '%s:%s' % (c, st['source_ref']), cwd=cdir)
        log(r.stderr.strip()[-400:])
        ls = git('ls-remote', 'origin', st['source_ref'], cwd=cdir).stdout.split()[0]
        assert ls == c, ls
        log('[build] temp ref confirmed -> %s' % ls)
    else:
        log('[build] --no-push: dry run only')
    save_state(name, st)
    log('[build] state saved: %s' % state_path(name))


# ----------------------------------------------------------------------------- dispatch
def find_run(title, exclude_ids):
    _, data = api('GET', '/repos/%s/actions/workflows/savesync-archive.yml/runs?event=workflow_dispatch&per_page=100' % REPO)
    runs = data.get('workflow_runs', [])
    cands = [r for r in runs if r.get('display_title') == title and r['id'] not in exclude_ids]
    cands.sort(key=lambda r: r['created_at'])
    return cands


def cmd_dispatch(a):
    st = load_state(a.name)
    ev = ev_dir(a.name)
    title = 'SaveSync Archive ' + st['tag']
    _, before = api('GET', '/repos/%s/actions/workflows/savesync-archive.yml/runs?event=workflow_dispatch&per_page=100' % REPO)
    seen = {r['id'] for r in before.get('workflow_runs', []) if r.get('display_title') == title}
    inputs = {'target_sha': st['c_sha'], 'source_ref': st['source_ref'], 'archive_seq': str(st['archive_seq']),
              'tag_name': st['tag'], 'requester': st['requester'], 'part_mib': str(st['part_mib']), 'run_id': st['run_id']}
    (ev / 'dispatch-request.json').write_text(json.dumps({'ref': 'main', 'inputs': inputs}, ensure_ascii=False, indent=1), encoding='utf-8')
    t_dispatch = time.time()
    code, _ = api('POST', '/repos/%s/actions/workflows/savesync-archive.yml/dispatches' % REPO,
                  body={'ref': 'main', 'inputs': inputs}, ok=(204,))
    log('[dispatch] POST dispatches -> HTTP %s at %s' % (code, time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())))
    st['dispatched_at_utc'] = time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()); st['dispatched_epoch'] = t_dispatch
    save_state(a.name, st)

    run = None
    deadline = time.time() + 180
    while time.time() < deadline and run is None:
        for r in find_run(title, seen):
            run = r
            break
        if run is None:
            time.sleep(4)
    if run is None:
        raise RuntimeError('run with display_title %r did not appear within 180s' % title)
    run_id = run['id']
    log('[dispatch] run id=%s url=%s display_title=%r name=%r status=%s' % (run_id, run.get('html_url'), run.get('display_title'), run.get('name'), run.get('status')))
    st['run'] = {k: run.get(k) for k in ('id', 'html_url', 'display_title', 'name', 'head_sha', 'head_branch', 'event', 'created_at', 'run_started_at', 'status', 'conclusion')}
    save_state(a.name, st)
    last = None
    t0 = time.time()
    while time.time() - t0 < a.timeout:
        _, r = api('GET', '/repos/%s/actions/runs/%s' % (REPO, run_id))
        cur = (r.get('status'), r.get('conclusion'))
        if cur != last:
            log('[dispatch] t=%3ds status=%s conclusion=%s' % (int(time.time() - t0), cur[0], cur[1]))
            last = cur
        if r.get('status') == 'completed':
            st['run'].update({k: r.get(k) for k in ('status', 'conclusion', 'created_at', 'run_started_at', 'updated_at', 'html_url', 'display_title', 'name', 'head_sha', 'head_branch')})
            break
        time.sleep(a.interval)
    else:
        raise RuntimeError('run %s did not complete within %ss' % (run_id, a.timeout))
    st['run']['observed_epoch'] = time.time()
    save_state(a.name, st)
    (ev / 'run.json').write_text(json.dumps(st['run'], ensure_ascii=False, indent=1), encoding='utf-8')
    log('[dispatch] completed: conclusion=%s, observed duration=%.0fs (run_started_at=%s updated_at=%s)' % (st['run']['conclusion'], time.time() - t0, st['run'].get('run_started_at'), st['run'].get('updated_at')))

    # fetch run logs (zip) for evidence + summary extraction
    try:
        req = urllib.request.Request('https://api.github.com/repos/%s/actions/runs/%s/logs' % (REPO, run_id),
                                     headers={'Authorization': 'Bearer ' + TOKEN, 'User-Agent': 'savesync-workflow-h-real-test'})
        with OPENER.open(req, timeout=120) as resp:
            blob = resp.read()
        zpath = ev / ('run-%s-logs.zip' % run_id)
        zpath.write_bytes(blob)
        log('[dispatch] logs downloaded: %d bytes' % len(blob))
        full = []
        zf = zipfile.ZipFile(io.BytesIO(blob))
        names = zf.namelist()
        log('[dispatch] log members: %s' % names)
        for n in names:
            if n.endswith('/'):
                continue
            try:
                full.append('===== %s =====\n' % n + zf.read(n).decode('utf-8', 'replace'))
            except Exception as e:
                full.append('===== %s ===== (decode error %s)' % (n, e))
        text = '\n'.join(full)
        (ev / 'run.log').write_text(text, encoding='utf-8')
        st['log_file'] = str(ev / 'run.log')
        m = re.search(r'SAVESYNC_ARCHIVE_SUMMARY_BEGIN\s*\n[^\n]*?(\{[^\n]*\})\s*\n[^\n]*SAVESYNC_ARCHIVE_SUMMARY_END', text)
        if m:
            try:
                st['summary'] = json.loads(m.group(1))
                (ev / 'summary.json').write_text(json.dumps(st['summary'], ensure_ascii=False, indent=1), encoding='utf-8')
                log('[dispatch] SAVESYNC_ARCHIVE_SUMMARY extracted')
            except Exception as e:
                log('[dispatch] summary JSON parse failed: %s :: %s' % (e, m.group(1)[:300]))
        else:
            log('[dispatch] summary markers not found in log')
        save_state(a.name, st)
    except Exception as e:
        log('[dispatch] WARN: failed to fetch run logs: %s' % scrub(e))


# ----------------------------------------------------------------------------- verify
def get_release(tag):
    try:
        code, rel = api('GET', '/repos/%s/releases/tags/%s' % (REPO, urllib.parse.quote(tag, safe='')), ok=(200, 404))
    except RuntimeError as e:
        return None
    if code == 404:
        return None
    return rel


def get_tag_sha(tag):
    r = git('ls-remote', 'https://github.com/%s.git' % REPO, 'refs/tags/%s' % tag, 'refs/tags/%s^{}' % tag)
    lines = [l.split() for l in r.stdout.splitlines() if l.strip()]
    return lines[-1][0] if lines else None


def cmd_verify(a):
    st = load_state(a.name)
    ev = ev_dir(a.name)
    tag = st['tag']; c = st['c_sha']; seq = st['archive_seq']; pm = st['part_mib']
    results = []

    def chk(name, ok, detail=''):
        results.append({'check': name, 'ok': bool(ok), 'detail': str(detail)})
        log(('PASS ' if ok else 'FAIL ') + name + ((' :: ' + str(detail)) if detail != '' else ''))

    rel = get_release(tag)
    chk('release exists for tag', rel is not None)
    if rel is None:
        (ev / 'verify.json').write_text(json.dumps(results, ensure_ascii=False, indent=1), encoding='utf-8')
        return
    (ev / 'release.json').write_text(json.dumps(rel, ensure_ascii=False, indent=1), encoding='utf-8')
    (ev / 'release-notes.md').write_text(rel.get('body') or '', encoding='utf-8')
    chk('release published (draft=false)', rel.get('draft') is False, rel.get('draft'))
    chk('release tag_name == tag_name input', rel.get('tag_name') == tag, rel.get('tag_name'))
    chk('release prerelease=false', rel.get('prerelease') is False, rel.get('prerelease'))
    chk('release target_commitish == target_sha', rel.get('target_commitish') == c, rel.get('target_commitish'))
    tsha = get_tag_sha(tag)
    chk('git tag -> target_sha C', tsha == c, tsha)
    assets = rel.get('assets', [])
    names = sorted(x['name'] for x in assets)
    zip_parts = sorted(x['name'] for x in assets if x['name'].endswith('.zip'))
    sums_name = '%s-SHA256SUMS.txt' % seq
    expected_parts = ['%s-part-%03d.zip' % (seq, i) for i in range(1, len(zip_parts) + 1)]
    chk('assets = contiguous <seq>-part-001..N.zip + <seq>-SHA256SUMS.txt', zip_parts == expected_parts and sums_name in names and len(names) == len(expected_parts) + 1, names)
    chk('asset count >= 2 parts (multi-part)', len(zip_parts) >= 2, len(zip_parts))
    by_name = {x['name']: x for x in assets}
    sizes = [by_name[n]['size'] for n in expected_parts]
    part_bytes = pm * 1024 * 1024
    chk('every part 0 < size <= part_mib bytes', all(0 < s <= part_bytes for s in sizes), sizes[:3] + ['...'] + sizes[-2:])
    chk('every part size < 2 GiB (2147483648)', all(s < 2147483648 for s in sizes))
    chk('all non-final parts exactly == part_mib bytes', all(s == part_bytes for s in sizes[:-1]), '%d parts @ %d bytes' % (len(sizes) - 1, part_bytes))
    chk('all assets state=uploaded', all(x.get('state') == 'uploaded' for x in assets), set(x.get('state') for x in assets))
    digests = {x['name']: x.get('digest') for x in assets}
    chk('all assets expose sha256 digest', all((d or '').startswith('sha256:') for d in digests.values()), {k: (v or '')[:20] for k, v in digests.items()})

    # download the small SHA256SUMS asset and cross-check
    dl = ev / 'downloaded'
    dl.mkdir(exist_ok=True)
    sa = by_name.get(sums_name)
    if sa is not None:
        n, h = download_asset(sa['id'], dl / sums_name)
        sums_path = dl / sums_name
        lines = [l for l in sums_path.read_text(encoding='utf-8').splitlines() if l.strip()]
        expected_sha = {}
        for line in lines:
            hh, nn = line.split(None, 1)
            expected_sha[nn.strip().lstrip('*')] = hh
        chk('SHA256SUMS lists exactly the part assets', sorted(expected_sha) == expected_parts, sorted(expected_sha)[:3])
        bad = [n for n in expected_parts if digests.get(n) != 'sha256:' + expected_sha.get(n, '')]
        chk('asset digest == SHA256SUMS sha256 for every part', not bad, bad)
        renamed = [l for l in lines if l.split(None, 1)[1].strip().startswith('*')]
        chk('SHA256SUMS uses plain "sha256  filename" format (no * marker)', not renamed, renamed[:2])

    # summary from run log
    s = st.get('summary')
    chk('run log contains SAVESYNC_ARCHIVE_SUMMARY JSON', s is not None)
    if s:
        chk('summary.ok=true', s.get('ok') is True)
        chk('summary.tag == tag', s.get('tag') == tag, s.get('tag'))
        chk('summary.target_sha == C', s.get('target_sha') == c)
        chk('summary.tag_sha == C', s.get('tag_sha') == c)
        chk('summary.release_id == release id', s.get('release_id') == rel.get('id'), (s.get('release_id'), rel.get('id')))
        chk('summary.part_count == #part assets', s.get('part_count') == len(zip_parts), (s.get('part_count'), len(zip_parts)))
        chk('summary.asset_count == #assets', s.get('asset_count') == len(assets), (s.get('asset_count'), len(assets)))
        chk('sum(part sizes) == summary.archive_size_bytes', sum(sizes) == s.get('archive_size_bytes'), (sum(sizes), s.get('archive_size_bytes')))
        chk('summary archive_sha256 is 64 hex', bool(re.fullmatch(r'[0-9a-f]{64}', s.get('archive_sha256', ''))), s.get('archive_sha256'))
        chk('summary parts sha256 match SHA256SUMS', {x['name']: x['sha256'] for x in s.get('assets', []) if x['name'].endswith('.zip')} == expected_sha, '')
        chk('elapsed/package/upload timings recorded', all(isinstance(s.get(k), (int, float)) for k in ('package_seconds', 'upload_seconds', 'elapsed_seconds')), {k: s.get(k) for k in ('package_seconds', 'upload_seconds', 'elapsed_seconds')})

    # release notes content
    body = rel.get('body') or ''
    needles = [tag, c, 'archive_seq', 'requester', 'SaveSync', 'voxy', 'copy /b', 'cat %s-part-*.zip > merged.zip' % seq, 'SHA-256', 'savesync-archive-seq.txt']
    needles += [n for n in expected_parts[:1]]
    missing = [n for n in needles if n not in body]
    chk('release notes contain tag/C/seq/requester/part list/recovery instructions', not missing, missing)
    chk('release notes contain windows copy /b listing all parts', ('copy /b ' + '+'.join(expected_parts) + ' merged.zip') in body)
    chk('notes name the archive zip sha256', (s or {}).get('archive_sha256', 'x') in body)

    # remote refs
    _, ref = api('GET', '/repos/%s/git/ref/heads/main' % REPO)
    chk('main unchanged (== pre-test main_sha)', ref['object']['sha'] == st['main_sha'], (ref['object']['sha'], st['main_sha']))
    r = git('ls-remote', 'https://github.com/%s.git' % REPO, st['source_ref'])
    chk('temp source_ref still exists (workflow does not delete it)', r.stdout.split()[0] == c if r.stdout.strip() else False, r.stdout.strip())
    # other branches untouched? (compare with the set recorded before the test; archive-e2e may exist)
    _, branches = api('GET', '/repos/%s/branches?per_page=100' % REPO)
    now_branches = {b['name']: b['commit']['sha'] for b in branches}
    chk('no branch created/modified by the archive run', now_branches == st.get('branches_before'), '%s vs %s' % (sorted(now_branches), sorted(st.get('branches_before', {}))))

    ev_json = ev / 'verify.json'
    ev_json.write_text(json.dumps(results, ensure_ascii=False, indent=1), encoding='utf-8')
    failed = [r for r in results if not r['ok']]
    log('\nVERIFY RESULT: %d checks, %d failed' % (len(results), len(failed)))
    if failed:
        for f in failed:
            log('  FAILED: %s :: %s' % (f['check'], f['detail']))
        sys.exit(2)


def cmd_download(a):
    """Download every asset, hash parts, reassemble, compare to summary archive sha256."""
    st = load_state(a.name)
    ev = ev_dir(a.name)
    rel = get_release(st['tag'])
    assert rel is not None
    s = st.get('summary') or {}
    dl = HOME / 'downloads' / a.name
    if dl.exists():
        shutil.rmtree(dl)
    dl.mkdir(parents=True)
    assets = sorted(rel['assets'], key=lambda x: x['name'])
    parts = [x for x in assets if x['name'].endswith('.zip')]
    sums = [x for x in assets if x['name'].endswith('SHA256SUMS.txt')][0]
    n, h = download_asset(sums['id'], dl / sums['name'])
    expected = {}
    for line in (dl / sums['name']).read_text(encoding='utf-8').splitlines():
        if line.strip():
            hh, nn = line.split(None, 1)
            expected[nn.strip()] = hh
    results = []
    t0 = time.time()
    for x in parts:
        dest = dl / x['name']
        n, h = download_asset(x['id'], dest)
        ok = (n == x['size']) and (h == expected.get(x['name'])) and (x.get('digest') == 'sha256:' + h)
        results.append({'check': 'download+sha256 ' + x['name'], 'ok': bool(ok), 'detail': '%d bytes sha256=%s' % (n, h)})
        log(('PASS ' if ok else 'FAIL ') + 'downloaded %s: %d bytes sha256=%s' % (x['name'], n, h))
    merged = dl / 'merged.zip'
    hm = hashlib.sha256()
    total = 0
    with open(merged, 'wb') as out:
        for x in parts:
            data_path = dl / x['name']
            with open(data_path, 'rb') as fh:
                while True:
                    chunk = fh.read(1 << 20)
                    if not chunk:
                        break
                    out.write(chunk)
                    hm.update(chunk)
                    total += len(chunk)
    merged_sha = hm.hexdigest()
    ok = (merged_sha == s.get('archive_sha256')) and (total == s.get('archive_size_bytes'))
    results.append({'check': 'reassembled merged.zip sha256 == summary.archive_sha256', 'ok': bool(ok), 'detail': '%s bytes sha256=%s' % (total, merged_sha)})
    log(('PASS ' if ok else 'FAIL ') + 'reassembled merged.zip: %d bytes sha256=%s (summary %s)' % (total, merged_sha, s.get('archive_sha256')))
    # zip sanity: central directory readable + expected entries
    try:
        zf = zipfile.ZipFile(merged)
        names = zf.namelist()
        files = [n for n in names if not n.endswith('/')]
        bad = zf.testzip()
        zok = bad is None and len(files) > 0 and not any(n.startswith('.github/') or n == 'savesync-archive-seq.txt' or n.startswith('.git/') for n in names) and all(k in names for k in ('level.dat', '.gitignore', 'region/r.0.0.mca'))
        results.append({'check': 'merged zip readable, testzip OK, excludes .github/.git/seq, contains level.dat/.gitignore/region', 'ok': bool(zok), 'detail': 'files=%d entries=%d bad=%r' % (len(files), len(names), bad)})
        log(('PASS ' if zok else 'FAIL ') + 'merged zip: files=%d entries=%d testzip_bad=%r' % (len(files), len(names), bad))
        # removed voxy/logs must not be in the archive
        forbidden = [n for n in names if n.startswith('voxy/') or n.startswith('logs/') or n == 'session.lock' or n.startswith('crash-reports/')]
        results.append({'check': 'merged zip contains no voxy/, logs/, session.lock, crash-reports/', 'ok': not forbidden, 'detail': forbidden[:5]})
        log(('PASS ' if not forbidden else 'FAIL ') + 'merged zip forbidden path check: %r' % (forbidden[:5],))
    except Exception as e:
        results.append({'check': 'merged zip readable', 'ok': False, 'detail': str(e)})
        log('FAIL zip check: %s' % e)
    results.append({'check': 'download seconds', 'ok': True, 'detail': round(time.time() - t0, 1)})
    (ev / 'download-verify.json').write_text(json.dumps(results, ensure_ascii=False, indent=1), encoding='utf-8')
    log('[download] %.1fs; files kept at %s (delete manually or with --keep false)' % (time.time() - t0, dl))
    failed = [r for r in results if not r['ok']]
    if failed:
        sys.exit(2)
    if not a.keep:
        shutil.rmtree(dl, ignore_errors=True)
        log('[download] removed local downloads (D: space reclaimed)')


# ----------------------------------------------------------------------------- cleanup
def cmd_cleanup(a):
    st = load_state(a.name)
    ev = ev_dir(a.name)
    tag = st['tag']
    out = []
    # delete all releases with this tag (draft or published), by id
    rel_ids = []
    page = 1
    while True:
        _, rels = api('GET', '/repos/%s/releases?per_page=100&page=%d' % (REPO, page))
        if not rels:
            break
        for r in rels:
            if r.get('tag_name') == tag:
                rel_ids.append(r['id'])
        if len(rels) < 100:
            break
        page += 1
    for rid in rel_ids:
        code, _ = api('DELETE', '/repos/%s/releases/%s' % (REPO, rid), ok=(204, 404))
        out.append('DELETE release id=%s -> HTTP %s' % (rid, code))
    # delete tag ref if present
    tag_sha = get_tag_sha(tag)
    if tag_sha is not None:
        try:
            code, _ = api('DELETE', '/repos/%s/git/refs/tags/%s' % (REPO, urllib.parse.quote(tag, safe='')), ok=(204, 404, 422))
            out.append('DELETE tag %s (was %s) -> HTTP %s' % (tag, tag_sha, code))
        except Exception as e:
            out.append('DELETE tag failed: %s' % scrub(e))
    else:
        out.append('tag %s already absent' % tag)
    # delete temp ref (if requested)
    if not a.keep_ref:
        r = git('push', 'https://github.com/%s.git' % REPO, ':%s' % st['source_ref'], check=False)
        out.append('git push delete %s rc=%s' % (st['source_ref'], r.returncode))
    # verify clean
    checks = []
    after = get_release(tag)
    checks.append(('release gone', after is None, 'release id %s' % (after or {}).get('id')))
    checks.append(('tag gone', get_tag_sha(tag) is None, get_tag_sha(tag)))
    r = git('ls-remote', 'https://github.com/%s.git' % REPO, st['source_ref'])
    checks.append(('temp ref gone', not r.stdout.strip(), r.stdout.strip()[:80]))
    _, ref = api('GET', '/repos/%s/git/ref/heads/main' % REPO)
    checks.append(('main unchanged == pre-test main_sha', ref['object']['sha'] == st['main_sha'], ref['object']['sha']))
    _, rels = api('GET', '/repos/%s/releases?per_page=100' % REPO)
    checks.append(('no other release with our test tag', all(x['tag_name'] != tag for x in rels), [x['tag_name'] for x in rels]))
    _, refs = api('GET', '/repos/%s/git/matching-refs/savesync-archive' % REPO)
    mine = [x['ref'] for x in refs if x['ref'].endswith('/test-' + st['name'])]
    checks.append(('our refs/savesync-archive/test-%s gone' % st['name'], not mine, mine))
    res = {'tag': tag, 'actions': out, 'checks': [{'check': c, 'ok': bool(o), 'detail': str(d)} for c, o, d in checks]}
    (ev / 'cleanup.json').write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding='utf-8')
    for line in out:
        log('[cleanup] ' + line)
    for c, o, d in checks:
        log(('PASS ' if o else 'FAIL ') + c + ' :: ' + str(d))
    if not all(o for _, o, _ in checks):
        sys.exit(2)


# ----------------------------------------------------------------------------- failure case
def cmd_failure(a):
    """Dispatch an intentionally invalid request; expect a failed run with no release/tag side effects."""
    name = a.name
    tag = a.tag
    inputs = {'target_sha': a.target_sha, 'source_ref': a.source_ref, 'archive_seq': a.archive_seq,
              'tag_name': tag, 'requester': 'SaveSync', 'part_mib': a.part_mib, 'run_id': a.run_id}
    ev = ev_dir(name)
    ev.mkdir(parents=True, exist_ok=True)
    (ev / 'dispatch-request.json').write_text(json.dumps({'ref': 'main', 'inputs': inputs}, ensure_ascii=False, indent=1), encoding='utf-8')
    title = 'SaveSync Archive ' + tag
    _, before = api('GET', '/repos/%s/actions/workflows/savesync-archive.yml/runs?event=workflow_dispatch&per_page=100' % REPO)
    seen = {r['id'] for r in before.get('workflow_runs', []) if r.get('display_title') == title}
    t0 = time.time()
    code, _ = api('POST', '/repos/%s/actions/workflows/savesync-archive.yml/dispatches' % REPO, body={'ref': 'main', 'inputs': inputs}, ok=(204,))
    log('[failure:%s] dispatch HTTP %s' % (name, code))
    run = None
    deadline = time.time() + 180
    while time.time() < deadline and run is None:
        for r in find_run(title, seen):
            run = r; break
        if run is None:
            time.sleep(4)
    if run is None:
        raise RuntimeError('failure-case run did not appear')
    log('[failure:%s] run id=%s url=%s' % (name, run['id'], run.get('html_url')))
    st = {'name': name, 'tag': tag, 'run': {'id': run['id'], 'html_url': run.get('html_url'), 'display_title': run.get('display_title')}, 'inputs': inputs}
    while time.time() - t0 < a.timeout:
        _, r = api('GET', '/repos/%s/actions/runs/%s' % (REPO, run['id']))
        if r.get('status') == 'completed':
            st['run'].update({k: r.get(k) for k in ('status', 'conclusion', 'created_at', 'run_started_at', 'updated_at', 'display_title', 'name')})
            break
        time.sleep(a.interval)
    else:
        raise RuntimeError('failure-case run did not complete')
    log('[failure:%s] conclusion=%s after %.0fs' % (name, st['run']['conclusion'], time.time() - t0))
    # logs for the error message
    try:
        req = urllib.request.Request('https://api.github.com/repos/%s/actions/runs/%s/logs' % (REPO, run['id']),
                                     headers={'Authorization': 'Bearer ' + TOKEN, 'User-Agent': 'savesync-workflow-h-real-test'})
        with OPENER.open(req, timeout=120) as resp:
            blob = resp.read()
        (ev / 'run-logs.zip').write_bytes(blob)
        zf = zipfile.ZipFile(io.BytesIO(blob))
        txt = '\n'.join('===== %s =====\n' % n + zf.read(n).decode('utf-8', 'replace') for n in zf.namelist() if not n.endswith('/'))
        (ev / 'run.log').write_text(txt, encoding='utf-8')
        errs = [l for l in txt.splitlines() if '::error::' in l or 'error' in l.lower() and 'Error:' in l][:8]
        st['error_lines'] = [scrub(x)[-300:] for x in errs]
        for x in st['error_lines']:
            log('[failure:%s] ' % name + x[-260:])
    except Exception as e:
        log('[failure:%s] WARN logs: %s' % (name, scrub(e)))
    # side effects must be absent
    checks = []
    checks.append(('run conclusion == failure', st['run']['conclusion'] == 'failure', st['run']['conclusion']))
    checks.append(('no release for tag', get_release(tag) is None, ''))
    checks.append(('no tag', get_tag_sha(tag) is None, ''))
    _, ref = api('GET', '/repos/%s/git/ref/heads/main' % REPO)
    checks.append(('main unchanged', ref['object']['sha'] == a.main_sha, ref['object']['sha']))
    _, rels = api('GET', '/repos/%s/releases?per_page=100' % REPO)
    checks.append(('no release with our test tag among repo releases', all(x['tag_name'] != tag for x in rels), [x['tag_name'] for x in rels]))
    st['checks'] = [{'check': c, 'ok': bool(o), 'detail': str(d)} for c, o, d in checks]
    (ev / 'failure-result.json').write_text(json.dumps(st, ensure_ascii=False, indent=1), encoding='utf-8')
    for c, o, d in checks:
        log(('PASS ' if o else 'FAIL ') + c + ' :: ' + str(d))
    if not all(o for _, o, _ in checks):
        sys.exit(2)


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest='cmd', required=True)
    b = sub.add_parser('build'); b.add_argument('--name', required=True); b.add_argument('--seq', type=int, default=0)
    b.add_argument('--part-mib', type=int, default=64); b.add_argument('--requester', default='SaveSync')
    b.add_argument('--run-id', default=None); b.add_argument('--tag', default=None); b.add_argument('--no-push', action='store_true'); b.add_argument('--base-branch', default='archive-e2e')
    b.set_defaults(fn=cmd_build)
    d = sub.add_parser('dispatch'); d.add_argument('--name', required=True); d.add_argument('--timeout', type=int, default=1500); d.add_argument('--interval', type=int, default=6); d.set_defaults(fn=cmd_dispatch)
    v = sub.add_parser('verify'); v.add_argument('--name', required=True); v.set_defaults(fn=cmd_verify)
    w = sub.add_parser('download'); w.add_argument('--name', required=True); w.add_argument('--keep', action='store_true'); w.set_defaults(fn=cmd_download)
    c = sub.add_parser('cleanup'); c.add_argument('--name', required=True); c.add_argument('--keep-ref', action='store_true'); c.set_defaults(fn=cmd_cleanup)
    f = sub.add_parser('failure'); f.add_argument('--name', required=True); f.add_argument('--tag', required=True); f.add_argument('--target-sha', required=True)
    f.add_argument('--source-ref', default='refs/savesync-archive/test-missing'); f.add_argument('--archive-seq', default='0')
    f.add_argument('--part-mib', default='1800'); f.add_argument('--run-id', required=True); f.add_argument('--main-sha', required=True)
    f.add_argument('--timeout', type=int, default=900); f.add_argument('--interval', type=int, default=5); f.set_defaults(fn=cmd_failure)
    a = ap.parse_args()
    a.fn(a)


if __name__ == '__main__':
    main()
