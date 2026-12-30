#!/usr/bin/env python3
"""Independent API-side verification of e2e-h's real archive run (run 52757949599)."""
import hashlib, io, json, os, re, shutil, sys, time, urllib.request, zipfile
from pathlib import Path
sys.path.insert(0, r'D:\savesync-work\real')
import wf_test as w

EV = w.ev_dir('e2e-run2')
TAG = '0-adf4db23610d6ab88edd612851bb8c786b03eb20-SaveSync-2026-12-30-21.15'
C = 'adf4db23610d6ab88edd612851bb8c786b03eb20'
RUN_ID = 52757949599
RELEASE_ID = 503958906
MAIN_EXPECT = '384914aa02bd0093fc212f02fdcf97568ac7d24e'
results = []


def chk(name, ok, detail=''):
    results.append({'check': name, 'ok': bool(ok), 'detail': str(detail)})
    print(('PASS ' if ok else 'FAIL ') + name + ((' :: ' + str(detail)) if detail != '' else ''))


# ---- run ----
_, run = w.api('GET', '/repos/%s/actions/runs/%s' % (w.REPO, RUN_ID))
(EV / 'run.json').write_text(json.dumps(run, ensure_ascii=False, indent=1), encoding='utf-8')
chk('run conclusion == success', run.get('conclusion') == 'success', run.get('conclusion'))
chk('run display_title == SaveSync Archive <tag>', run.get('display_title') == 'SaveSync Archive ' + TAG, run.get('display_title'))
chk('run name == SaveSync Archive <tag>', run.get('name') == 'SaveSync Archive ' + TAG, run.get('name'))
chk('run head_branch == main', run.get('head_branch') == 'main', run.get('head_branch'))
print('run timings: created=%s started=%s updated=%s' % (run.get('created_at'), run.get('run_started_at'), run.get('updated_at')))

# ---- logs + summary ----
req = urllib.request.Request('https://api.github.com/repos/%s/actions/runs/%s/logs' % (w.REPO, RUN_ID),
                             headers={'Authorization': 'Bearer ' + w.TOKEN, 'User-Agent': 'savesync-workflow-h-real-test'})
with w.OPENER.open(req, timeout=120) as resp:
    blob = resp.read()
(EV / ('run-%s-logs.zip' % RUN_ID)).write_bytes(blob)
zf = zipfile.ZipFile(io.BytesIO(blob))
txt = '\n'.join('===== %s =====\n' % n + zf.read(n).decode('utf-8', 'replace') for n in zf.namelist() if not n.endswith('/'))
(EV / 'run.log').write_text(txt, encoding='utf-8')
m = re.search(r'SAVESYNC_ARCHIVE_SUMMARY_BEGIN\s*\n[^\n]*?(\{[^\n]*\})\s*\n[^\n]*SAVESYNC_ARCHIVE_SUMMARY_END', txt)
s = json.loads(m.group(1)) if m else None
chk('run log contains SAVESYNC_ARCHIVE_SUMMARY', s is not None)
if s:
    (EV / 'summary.json').write_text(json.dumps(s, ensure_ascii=False, indent=1), encoding='utf-8')
    chk('summary.ok=true, tag/C match', s.get('ok') is True and s.get('tag') == TAG and s.get('target_sha') == C and s.get('tag_sha') == C, {k: s.get(k) for k in ('ok', 'tag', 'target_sha', 'tag_sha')})
    chk('summary part_count/asset_count/archive_size', s.get('part_count') == 1 and s.get('asset_count') == 2 and s.get('archive_size_bytes') == 1951189, {k: s.get(k) for k in ('part_count', 'asset_count', 'archive_size_bytes', 'archive_sha256')})
    chk('summary timings recorded', all(isinstance(s.get(k), (int, float)) for k in ('package_seconds', 'upload_seconds', 'elapsed_seconds')), {k: s.get(k) for k in ('package_seconds', 'upload_seconds', 'elapsed_seconds')})

# ---- release / tag ----
_, rel = w.api('GET', '/repos/%s/releases/tags/%s' % (w.REPO, TAG))
(EV / 'release.json').write_text(json.dumps(rel, ensure_ascii=False, indent=1), encoding='utf-8')
(EV / 'release-notes.md').write_text(rel.get('body') or '', encoding='utf-8')
chk('release id == 503958906', rel.get('id') == RELEASE_ID, rel.get('id'))
chk('release published (draft=false), prerelease=false', rel.get('draft') is False and rel.get('prerelease') is False, (rel.get('draft'), rel.get('prerelease')))
chk('release tag_name == tag', rel.get('tag_name') == TAG, rel.get('tag_name'))
chk('release target_commitish == C', rel.get('target_commitish') == C, rel.get('target_commitish'))
chk('release html_url', rel.get('html_url') == 'https://github.com/%s/releases/tag/%s' % (w.REPO, TAG), rel.get('html_url'))
tsha = w.get_tag_sha(TAG)
chk('git tag -> C', tsha == C, tsha)
assets = rel.get('assets', [])
names = sorted(a['name'] for a in assets)
chk('assets == 0-part-001.zip + 0-SHA256SUMS.txt', names == ['0-SHA256SUMS.txt', '0-part-001.zip'], names)
by = {a['name']: a for a in assets}
part = by.get('0-part-001.zip', {})
sums = by.get('0-SHA256SUMS.txt', {})
chk('part size == 1,951,189 (< 2 GiB)', part.get('size') == 1951189 and part['size'] < 2147483648, part.get('size'))
chk('assets state=uploaded', all(a.get('state') == 'uploaded' for a in assets), [a.get('state') for a in assets])
chk('assets carry sha256 digest', all((a.get('digest') or '').startswith('sha256:') for a in assets), {a['name']: (a.get('digest') or '')[:24] for a in assets})

# ---- download both assets and verify ----
dl = EV / 'downloaded'
if dl.exists():
    w.rmtree(dl)
dl.mkdir(parents=True)
n1, h1 = w.download_asset(part['id'], dl / '0-part-001.zip')
n2, h2 = w.download_asset(sums['id'], dl / '0-SHA256SUMS.txt')
sums_txt = (dl / '0-SHA256SUMS.txt').read_text(encoding='utf-8')
(EV / 'SHA256SUMS.txt').write_text(sums_txt, encoding='utf-8')
chk('SHA256SUMS content == "2d424584...  0-part-001.zip"', sums_txt.strip() == '%s  0-part-001.zip' % h1, sums_txt.strip())
chk('downloaded part sha256 == asset digest == SHA256SUMS', h1 == part.get('digest', '')[7:] and ('sha256:' + h1) == part.get('digest') and h1 in sums_txt, h1)
chk('downloaded part size == asset size == SUMS-listed archive size', n1 == 1951189 == part.get('size'), n1)
chk('downloaded SHA256SUMS size == asset size == 81', n2 == 81 == sums.get('size'), n2)
if s:
    chk('downloaded part sha256 == summary.archive_sha256 (single-part archive)', h1 == s.get('archive_sha256'), h1)
    chk('summary digest matches asset digest', {a['name']: 'sha256:' + a['sha256'] for a in s.get('assets', [])} == {a['name']: a.get('digest') for a in assets}, '')

# ---- zip content vs C tree ----
z = zipfile.ZipFile(dl / '0-part-001.zip')
zn = z.namelist()
zfiles = sorted(n for n in zn if not n.endswith('/'))
bad = z.testzip()
chk('zip testzip OK', bad is None, bad)
# clone archive-e2e (now == C) shallow, compare tree names
cdir = w.HOME / 'repo-e2e'
w.rmtree(cdir)
w.git('clone', '--depth', '1', '--branch', 'archive-e2e', '--no-checkout', 'https://github.com/%s.git' % w.REPO, str(cdir))
tip = w.git('rev-parse', 'HEAD', cwd=cdir).stdout.strip()
chk('archive-e2e tip == C (worker force-pushed archive-e2e)', tip == C, tip)
tree = w.git('ls-tree', '-r', '--name-only', 'HEAD', cwd=cdir).stdout.splitlines()
expect = sorted(n for n in tree if not n.startswith('.github/') and n != 'savesync-archive-seq.txt')
chk('zip file list == C tree minus .github/ and savesync-archive-seq.txt (%d files)' % len(expect), zfiles == expect, 'zip=%d expect=%d' % (len(zfiles), len(expect)))
chk('zip excludes .github/, savesync-archive-seq.txt, .git/', not any(n.startswith('.github/') or n == 'savesync-archive-seq.txt' or n.startswith('.git/') for n in zn))
chk('zip excludes voxy/, logs/, session.lock, crash-reports/', not any(n.startswith('voxy/') or n.startswith('logs/') or n == 'session.lock' or n.startswith('crash-reports/') for n in zn))
# uncompressed size of files
uncomp = sum(i.file_size for i in z.infolist() if not i.is_dir())
chk('zip uncompressed file bytes == 4,279,206 (e2e reported)', uncomp == 4279206, uncomp)
# seq file in C == 1
seqv = w.git('show', 'HEAD:savesync-archive-seq.txt', cwd=cdir).stdout.strip()
chk('C savesync-archive-seq.txt == 1', seqv == '1', seqv)
wf_blob = w.git('rev-parse', 'HEAD:.github/workflows/savesync-archive.yml', cwd=cdir).stdout.strip()
chk('C workflow blob == v3 template blob b8b924dc...', wf_blob == 'b8b924dc27532ce012637546c8ee8321eeb25458', wf_blob)
# parent check: single root commit
parents = w.git('rev-list', '--parents', '-n', '1', 'HEAD', cwd=cdir).stdout.strip().split()
chk('C is a single root commit', len(parents) == 1, parents)

# ---- notes ----
body = rel.get('body') or ''
for needle in [TAG, C, '0', 'SaveSync', 'copy /b 0-part-001.zip merged.zip', 'cat 0-part-*.zip > merged.zip', 'voxy', 'SHA-256', 'savesync-archive-seq.txt', h1]:
    chk('notes contain %r' % needle[:48], needle in body)
chk('notes contain the actual archive sha256', (s or {}).get('archive_sha256', 'x') in body, (s or {}).get('archive_sha256'))

# ---- main / refs ----
_, ref = w.api('GET', '/repos/%s/git/ref/heads/main' % w.REPO)
chk('main unchanged == %s' % MAIN_EXPECT[:12], ref['object']['sha'] == MAIN_EXPECT, ref['object']['sha'])
_, refs = w.api('GET', '/repos/%s/git/matching-refs/savesync-archive' % w.REPO)
chk('staging refs cleaned (e2e refs none left)', refs == [], [x['ref'] for x in refs])
_, rels = w.api('GET', '/repos/%s/releases?per_page=100' % w.REPO)
chk('release list contains our tag as published', any(x['tag_name'] == TAG and x['draft'] is False for x in rels), [(x['tag_name'], x['draft']) for x in rels])
_, tags = w.api('GET', '/repos/%s/tags?per_page=100' % w.REPO)
chk('repo tags == [archive tag]', sorted(t['name'] for t in tags) == [TAG], [t['name'] for t in tags])

(EV / 'verify.json').write_text(json.dumps(results, ensure_ascii=False, indent=1), encoding='utf-8')
failed = [r for r in results if not r['ok']]
print('\nE2E VERIFY RESULT: %d checks, %d failed' % (len(results), len(failed)))
for f in failed:
    print('  FAILED:', f['check'], '::', f['detail'])
w.rmtree(dl)
sys.exit(2 if failed else 0)
