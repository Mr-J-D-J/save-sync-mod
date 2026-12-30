#!/usr/bin/env python3
"""Local dry-run of savesync-archive.yml's bash steps against a bare git remote and mock gh."""
import hashlib, json, os, random, re, shutil, subprocess, sys, threading, time, uuid
from pathlib import Path

sys.path.insert(0, r'D:\savesync-work\pylibs')
import yaml

WF = Path(r'E:\JavaProjects\save-sync-mod\scripts\archive-workflow\savesync-archive.yml')
MOCK = Path(r'D:\savesync-work\mock')
ROOT = MOCK / 'cases'
BASH = r'D:\git2_54\Git\bin\bash.exe'
GIT_EXE = r'D:\git2_54\Git\cmd\git.exe'
if not Path(GIT_EXE).exists():
    GIT_EXE = 'git'
REPO = 'Mr-J-D-J/Structure-1'
RUN_TEMP_BASE = MOCK / 'runner_tmp'

doc = yaml.safe_load(WF.read_text(encoding='utf-8'))
STEPS = [s['run'] for s in doc['jobs']['archive']['steps'] if 'run' in s]
SCRIPTS = ROOT / 'scripts'
SCRIPTS.mkdir(parents=True, exist_ok=True)
for i, s in enumerate(STEPS):
    (SCRIPTS / f'step{i}.sh').write_text(s, encoding='utf-8', newline='\n')


def win(p):
    return str(p).replace('\\', '/')


def msys(p):
    p = str(p).replace('\\', '/')
    m = re.match(r'^([A-Za-z]):/(.*)$', p)
    if m:
        return '/' + m.group(1).lower() + '/' + m.group(2)
    return p


def msys_pathlist(p):
    out = []
    for e in p.split(';'):
        e = e.strip()
        if e:
            out.append(msys(e))
    return ':'.join(out)


def run(cmd, cwd=None, env=None, check=True, input=None):
    r = subprocess.run(cmd, cwd=cwd, env=env, capture_output=True, text=True, encoding='utf-8', errors='replace', input=input)
    if check and r.returncode != 0:
        raise RuntimeError('cmd failed %r rc=%s\nSTDOUT:\n%s\nSTDERR:\n%s' % (cmd, r.returncode, r.stdout[-3000:], r.stderr[-3000:]))
    return r


def git(remote_or_repo=None, *args, check=True, input=None, cwd=None):
    cmd = [GIT_EXE]
    if remote_or_repo is not None:
        cmd += ['-C', win(remote_or_repo)]
    cmd += list(args)
    return run(cmd, check=check, input=input, cwd=cwd)


def git_bare(remote, *args, check=True):
    return run([GIT_EXE, '--git-dir', win(remote)] + list(args), check=check)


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


def rnd(n, seed):
    r = random.Random(seed)
    return r.randbytes(n)


def setup(name, big=3 * 1024 * 1024, archive_seq=0, seq_in_c=None, with_wf=True, with_seq_in_c=True,
          c_parent=False, tag=None, requester='SaveSync', part_mib=1, run_id=None):
    case = ROOT / name
    rmtree(case)
    case.mkdir(parents=True)
    remote = case / 'remote.git'
    seed = case / 'seed'
    ws = case / 'ws'
    state = case / 'state'
    state.mkdir()
    rtemp = RUN_TEMP_BASE / name
    rmtree(rtemp)
    rtemp.mkdir(parents=True)
    ghenv = case / 'github_env'
    ghenv.write_text('', encoding='utf-8')
    summary = case / 'step_summary.md'

    git(None, 'init', '--bare', '--initial-branch=main', win(remote))
    git(None, 'init', '-b', 'main', win(seed))
    git(seed, 'config', 'user.name', 'SaveSync')
    git(seed, 'config', 'user.email', 'savesync@localhost')
    git(seed, 'config', 'core.autocrlf', 'false')
    (seed / 'region').mkdir(parents=True, exist_ok=True)
    (seed / 'sub dir').mkdir(parents=True, exist_ok=True)
    (seed / '.gitignore').write_text('# >>> SaveSync managed >>>\nvoxy/\nsession.lock\nlogs/\ncrash-reports/\n*.tmp\n*.log\n*.bak\nlevel.dat_old\n.DS_Store\nThumbs.db\n!.sync-chunks/\n!.sync-chunks/**\n# <<< SaveSync managed <<<\n', encoding='utf-8')
    (seed / 'level.dat').write_bytes(rnd(4096, 1))
    (seed / 'region' / 'r.1.0.mca').write_bytes(rnd(big, 2))
    (seed / 'sub dir' / '涓枃 鏂囦欢.txt').write_text('浣犲ソ锛孲aveSync\n', encoding='utf-8')
    if with_wf:
        (seed / '.github' / 'workflows').mkdir(parents=True, exist_ok=True)
        shutil.copyfile(WF, seed / '.github' / 'workflows' / 'savesync-archive.yml')
    (seed / 'savesync-archive-seq.txt').write_text('0\n', encoding='utf-8')
    git(seed, 'add', '-A')
    git(seed, 'commit', '-q', '-m', 'main snapshot')
    main_sha = git(seed, 'rev-parse', 'HEAD').stdout.strip()
    git(seed, 'remote', 'add', 'origin', win(remote))
    git(seed, 'push', '-q', 'origin', 'main')

    # Build C (root commit) from the worktree: seq -> archive_seq+1, optional removals.
    if seq_in_c is None:
        seq_in_c = archive_seq + 1
    if with_seq_in_c:
        (seed / 'savesync-archive-seq.txt').write_text(str(seq_in_c) + '\n', encoding='utf-8')
    elif (seed / 'savesync-archive-seq.txt').exists():
        (seed / 'savesync-archive-seq.txt').unlink()
        git(seed, 'rm', '-q', '--cached', 'savesync-archive-seq.txt')
    if not with_wf and (seed / '.github').exists():
        rmtree(seed / '.github')
        git(seed, 'rm', '-q', '-r', '--cached', '.github')
    git(seed, 'add', '-A')
    tree = git(seed, 'write-tree').stdout.strip()
    if c_parent:
        c = git(seed, 'commit-tree', tree, '-p', main_sha, '-m', 'SaveSync archive snapshot (with parent)').stdout.strip()
    else:
        c = git(seed, 'commit-tree', tree, '-m', 'SaveSync archive snapshot').stdout.strip()
    source_ref = 'refs/savesync-archive/test-' + name
    git(seed, 'push', '-q', 'origin', f'{c}:{source_ref}')
    git(seed, 'reset', '-q', '--hard', 'main')
    git(seed, 'clean', '-qfd')

    git(None, 'clone', '-q', '--depth', '1', win(remote), win(ws))

    rid = run_id or str(uuid.uuid4())
    if tag is None:
        tag = f'test-{name}-{archive_seq}-{c}-SaveSync-2026-12-30-21.05'
    srv = make_upload_server(state)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    ctx = dict(name=name, case=case, remote=remote, seed=seed, ws=ws, state=state, rtemp=rtemp,
               ghenv=ghenv, summary=summary, c=c, main_sha=main_sha, source_ref=source_ref,
               rid=rid, tag=tag, requester=requester, part_mib=part_mib, archive_seq=archive_seq,
               env={}, results=[], upload_port=srv.server_address[1], upload_srv=srv)
    return ctx


def make_upload_server(state_dir):
    """Tiny mock of https://uploads.github.com/repos/<repo>/releases/<id>/assets?name=..."""
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
    import urllib.parse

    class H(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def _send(self, code, obj):
            body = json.dumps(obj).encode('utf-8')
            self.send_response(code)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_POST(self):
            parsed = urllib.parse.urlparse(self.path)
            m = re.match(r'^/repos/([^/]+/[^/]+)/releases/(\d+)/assets$', parsed.path)
            if not m:
                return self._send(404, {'message': 'not found: ' + parsed.path})
            name = (urllib.parse.parse_qs(parsed.query).get('name') or [''])[0]
            n = int(self.headers.get('Content-Length') or 0)
            h = hashlib.sha256()
            remain = n
            while remain > 0:
                chunk = self.rfile.read(min(1 << 20, remain))
                if not chunk:
                    break
                h.update(chunk)
                remain -= len(chunk)
            state = Path(self.server.state_dir)
            rels = json.loads((state / 'releases.json').read_text(encoding='utf-8'))
            ctrl = json.loads((state / 'ctrl.json').read_text(encoding='utf-8')) if (state / 'ctrl.json').exists() else {}
            rid = int(m.group(2))
            rel = next((r for r in rels if r['id'] == rid), None)
            if rel is None:
                return self._send(404, {'message': 'release not found'})
            fail_after = ctrl.get('fail_upload_after')
            if fail_after is not None and len(rel['assets']) >= int(fail_after):
                return self._send(502, {'message': 'simulated upload failure'})
            if any(a['name'] == name for a in rel['assets']):
                return self._send(422, {'message': 'already_exists'})
            a = {'id': 50000 + len(rel['assets']), 'name': name, 'size': n, 'state': 'uploaded',
                 'content_type': 'application/octet-stream', 'digest': 'sha256:' + h.hexdigest(),
                 'browser_download_url': 'http://127.0.0.1/asset/' + name}
            rel['assets'].append(a)
            (state / 'releases.json').write_text(json.dumps(rels, ensure_ascii=False, indent=1), encoding='utf-8')
            return self._send(201, a)

    srv = ThreadingHTTPServer(('127.0.0.1', 0), H)
    srv.state_dir = str(state_dir)
    return srv


def base_env(ctx, extra=None):
    env = os.environ.copy()
    env.update({
        'GITHUB_REPOSITORY': REPO, 'GITHUB_REF': 'refs/heads/main', 'GITHUB_RUN_ID': '987654321',
        'GITHUB_RUN_ATTEMPT': '1', 'GITHUB_SERVER_URL': 'https://github.com',
        'RUNNER_TEMP': win(ctx['rtemp']), 'GITHUB_WORKSPACE': win(ctx['ws']),
        'GITHUB_ENV': win(ctx['ghenv']), 'GITHUB_STEP_SUMMARY': win(ctx['summary']),
        'TARGET_SHA': ctx['c'], 'SOURCE_REF': ctx['source_ref'], 'ARCHIVE_SEQ': str(ctx['archive_seq']),
        'TAG_NAME': ctx['tag'], 'REQUESTER': ctx['requester'], 'PART_MIB': str(ctx['part_mib']),
        'RUN_ID': ctx['rid'], 'REPO': REPO, 'GH_TOKEN': 'dummy-local-token',
        'MOCK_STATE': win(ctx['state']), 'MOCK_REMOTE': win(ctx['remote']), 'MOCK_REPO': REPO,
        'SAVESYNC_UPLOAD_BASE_URL': 'http://127.0.0.1:%d' % ctx['upload_port'],
        'PATH': '/d/savesync-work/mock/bin:' + msys_pathlist(os.environ.get('PATH', '')),
        'LANG': 'C.UTF-8', 'LC_ALL': 'C.UTF-8',
    })
    if extra:
        env.update(extra)
    return env


def run_steps(ctx, extra=None, only=None, label=''):
    ctrl = {}
    if extra and 'MOCK_FAIL_UPLOAD_AFTER' in extra:
        ctrl['fail_upload_after'] = int(extra['MOCK_FAIL_UPLOAD_AFTER'])
    (ctx['state'] / 'ctrl.json').write_text(json.dumps(ctrl), encoding='utf-8')
    env = base_env(ctx, extra)
    envfile = ctx['ghenv']
    pos = len(envfile.read_text(encoding='utf-8'))
    idxs = list(range(len(STEPS))) if only is None else list(only)
    failed = False
    for i in idxs:
        if i == 3 and not failed and only is None:
            pass  # fallback always() runs even on success
        if i == 3 and only is not None:
            continue
        r = subprocess.run([BASH, msys(SCRIPTS / f'step{i}.sh')], cwd=win(ctx['ws']), env=env,
                           capture_output=True, text=True, encoding='utf-8', errors='replace')
        txt = envfile.read_text(encoding='utf-8')
        for line in txt[pos:].splitlines():
            if '=' in line:
                k, v = line.split('=', 1)
                env[k] = v
        pos = len(txt)
        ctx['results'].append({'step': i, 'rc': r.returncode, 'stdout': r.stdout, 'stderr': r.stderr, 'env': dict(env)})
        if r.returncode != 0:
            failed = True
            if only is not None:
                break
            # simulate GitHub: remaining non-always steps skipped; fallback (step index 3) still runs
            if i < 3:
                fb = 3
                r2 = subprocess.run([BASH, msys(SCRIPTS / f'step{fb}.sh')], cwd=win(ctx['ws']), env=env,
                                    capture_output=True, text=True, encoding='utf-8', errors='replace')
                txt = envfile.read_text(encoding='utf-8')
                for line in txt[pos:].splitlines():
                    if '=' in line:
                        k, v = line.split('=', 1)
                        env[k] = v
                pos = len(txt)
                ctx['results'].append({'step': fb, 'rc': r2.returncode, 'stdout': r2.stdout, 'stderr': r2.stderr, 'env': dict(env)})
            break
    ctx['env'] = env
    return ctx


def releases(ctx):
    f = ctx['state'] / 'releases.json'
    return json.loads(f.read_text(encoding='utf-8')) if f.exists() else []


def tag_sha(ctx, tag=None):
    tag = tag or ctx['tag']
    r = git_bare(ctx['remote'], 'rev-parse', '--verify', '--quiet', f'refs/tags/{tag}', check=False)
    return r.stdout.strip() if r.returncode == 0 else None


def ref_names(ctx):
    return git_bare(ctx['remote'], 'for-each-ref', '--format=%(refname) %(objectname)').stdout.strip()


def summary(ctx):
    for r in reversed(ctx['results']):
        m = re.search(r'SAVESYNC_ARCHIVE_SUMMARY_BEGIN\n(.*?)\nSAVESYNC_ARCHIVE_SUMMARY_END', r['stdout'], re.S)
        if m:
            return json.loads(m.group(1))
    return None


def last_log(ctx):
    r = ctx['results'][-1]
    return ('--- rc=%s ---\nSTDOUT:\n%s\nSTDERR:\n%s' % (r['rc'], r['stdout'], r['stderr']))


def show(name, ok, detail=''):
    print(('PASS ' if ok else 'FAIL ') + name + ((' :: ' + detail) if detail else ''))
    if not ok:
        globals()['FAILURES'] = globals().get('FAILURES', 0) + 1


FAILURES = 0
