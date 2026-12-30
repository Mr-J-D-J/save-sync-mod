#!/usr/bin/env python3
"""Real negative test: dispatching an archive for an EXISTING release tag must fail without touching it."""
import io, json, re, sys, time, urllib.request, uuid, zipfile
sys.path.insert(0, r'D:\savesync-work\real')
import wf_test as w

EV = w.ev_dir('fail-existingtag')
EV.mkdir(parents=True, exist_ok=True)
TAG = '0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15'
C = 'adf4db23610d6ab88edd612851bb8c786b03eb20'
MAIN = '384914aa02bd0093fc212f02fdcf97568ac7d24e'
tag_title = 'SaveSync Archive ' + TAG
_, rel_before = w.api('GET', '/repos/%s/releases/tags/%s' % (w.REPO, TAG))
inputs = {'target_sha': C, 'source_ref': 'refs/savesync-archive/test-reuse-attempt', 'archive_seq': '0',
          'tag_name': TAG, 'requester': 'SaveSync', 'part_mib': '1800', 'run_id': str(uuid.uuid4())}
(EV / 'dispatch-request.json').write_text(json.dumps({'ref': 'main', 'inputs': inputs}, ensure_ascii=False, indent=1), encoding='utf-8')
_, before = w.api('GET', '/repos/%s/actions/workflows/savesync-archive.yml/runs?event=workflow_dispatch&per_page=100' % w.REPO)
seen = {r['id'] for r in before.get('workflow_runs', []) if r.get('display_title') == tag_title}
t0 = time.time()
code, _ = w.api('POST', '/repos/%s/actions/workflows/savesync-archive.yml/dispatches' % w.REPO, body={'ref': 'main', 'inputs': inputs}, ok=(204,))
print('[existing-tag] dispatch HTTP', code)
run = None
while time.time() - t0 < 180 and run is None:
    for r in w.find_run(tag_title, seen):
        run = r; break
    if run is None:
        time.sleep(4)
assert run is not None, 'run not found'
print('[existing-tag] run', run['id'], run['html_url'])
res = {'run_id': run['id'], 'run_url': run['html_url'], 'tag': TAG, 'c': C,
       'release_before': {'id': rel_before['id'], 'published_at': rel_before.get('published_at'), 'assets': [(a['name'], a['size'], a.get('digest')) for a in rel_before['assets']]}}
while time.time() - t0 < 700:
    _, r = w.api('GET', '/repos/%s/actions/runs/%s' % (w.REPO, run['id']))
    if r.get('status') == 'completed':
        res['run'] = {k: r.get(k) for k in ('status', 'conclusion', 'display_title', 'name', 'head_branch', 'created_at', 'run_started_at', 'updated_at', 'html_url')}
        break
    time.sleep(5)
else:
    raise SystemExit('timeout waiting for run')
print('[existing-tag] conclusion=%s (%.0fs)' % (res['run']['conclusion'], time.time() - t0))
# logs
req = urllib.request.Request('https://api.github.com/repos/%s/actions/runs/%s/logs' % (w.REPO, run['id']),
                             headers={'Authorization': 'Bearer ' + w.TOKEN, 'User-Agent': 'savesync-workflow-h-real-test'})
with w.OPENER.open(req, timeout=120) as resp:
    blob = resp.read()
(EV / ('run-%s-logs.zip' % run['id'])).write_bytes(blob)
zf = zipfile.ZipFile(io.BytesIO(blob))
txt = '\n'.join(zf.read(n).decode('utf-8', 'replace') for n in zf.namelist() if not n.endswith('/'))
(EV / 'run.log').write_text(txt, encoding='utf-8')
errs = []
for line in txt.splitlines():
    l = re.sub(r'\x1b\[[0-9;]*m', '', line)
    l = re.sub(r'^\d{4}-\d\d-\d\dT[\d:.]+Z ', '', l).strip()
    if l.startswith('##[error]') or ('::error::' in l and not l.startswith('fail()') and 'echo' not in l[:40]):
        errs.append(l[:300])
res['error_lines'] = errs[:6]
for e in res['error_lines']:
    print('[existing-tag]', e)
# checks
checks = []
checks.append(('run conclusion == failure', res['run']['conclusion'] == 'failure', res['run']['conclusion']))
checks.append(('error says tag already exists (refused before any write)', any('refusing to overwrite: tag already exists on remote' in e for e in errs), errs[:2]))
_, rel_after = w.api('GET', '/repos/%s/releases/tags/%s' % (w.REPO, TAG))
after_sig = {'id': rel_after['id'], 'published_at': rel_after.get('published_at'), 'assets': [(a['name'], a['size'], a.get('digest')) for a in rel_after['assets']], 'draft': rel_after.get('draft'), 'body_sha': __import__('hashlib').sha256((rel_after.get('body') or '').encode()).hexdigest()}
before_sig = {'id': rel_before['id'], 'published_at': rel_before.get('published_at'), 'assets': [(a['name'], a['size'], a.get('digest')) for a in rel_before['assets']], 'draft': rel_before.get('draft'), 'body_sha': __import__('hashlib').sha256((rel_before.get('body') or '').encode()).hexdigest()}
checks.append(('existing release untouched (id/published_at/assets/body/draft identical)', after_sig == before_sig, json.dumps(after_sig)[:220]))
tsha = w.get_tag_sha(TAG)
checks.append(('existing tag still -> C', tsha == C, tsha))
_, ref = w.api('GET', '/repos/%s/git/ref/heads/main' % w.REPO)
checks.append(('main unchanged', ref['object']['sha'] == MAIN, ref['object']['sha']))
_, refs = w.api('GET', '/repos/%s/git/matching-refs/savesync-archive' % w.REPO)
checks.append(('no staging ref left by the refused attempt', refs == [], [x['ref'] for x in refs]))
res['checks'] = [{'check': c, 'ok': bool(o), 'detail': str(d)} for c, o, d in checks]
(EV / 'result.json').write_text(json.dumps(res, ensure_ascii=False, indent=1), encoding='utf-8')
for c, o, d in checks:
    print(('PASS ' if o else 'FAIL ') + c + (' :: ' + str(d) if d != '' else ''))
sys.exit(0 if all(o for _, o, _ in checks) else 2)
