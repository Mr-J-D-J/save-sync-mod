#!/usr/bin/env python3
import hashlib, json, os, sys
sys.path.insert(0, r'D:\savesync-work\mock')
from driver import *

OUT = MOCK / 'out'
OUT.mkdir(exist_ok=True)


def dump_logs(ctx):
    log = []
    for r in ctx['results']:
        log.append('=' * 70 + f"\nSTEP {r['step']} rc={r['rc']}\n" + '=' * 70 + '\n' + r['stdout'] + '\n--- STDERR ---\n' + r['stderr'])
    (OUT / (ctx['name'] + '.log')).write_text('\n'.join(log), encoding='utf-8')


# ---------------------------------------------------------------- case 1: multipart success
def case_success():
    ctx = setup('success', big=3 * 1024 * 1024, part_mib=1, requester='SaveSync 娴嬭瘯=1')
    run_steps(ctx)
    dump_logs(ctx)
    rels = releases(ctx)
    ok = ctx['results'][-1]['rc'] == 0 and all(r['rc'] == 0 for r in ctx['results'])
    show('success: all steps rc=0', ok, '' if ok else last_log(ctx))
    if not ok:
        return
    s = summary(ctx)
    show('success: summary OK', s is not None and s['ok'] is True)
    r = rels[0] if rels else {}
    assets = r.get('assets', [])
    parts = [a for a in assets if a['name'].endswith('.zip')]
    show('success: one published release', len(rels) == 1 and r.get('draft') is False and r.get('tag_name') == ctx['tag'], f"n={len(rels)} draft={r.get('draft')}")
    show('success: >=2 parts + SHA256SUMS', len(parts) >= 2 and any(a['name'] == '0-SHA256SUMS.txt' for a in assets), f"assets={[a['name'] for a in assets]}")
    show('success: tag -> C', tag_sha(ctx) == ctx['c'], f"tag={tag_sha(ctx)} c={ctx['c']}")
    show('success: part names ordered 001..', [a['name'] for a in parts] == [f'0-part-{i:03d}.zip' for i in range(1, len(parts) + 1)], str([a['name'] for a in parts]))
    show('success: every part < 2GiB and <= part_mib', all(0 < a['size'] <= 1024 * 1024 for a in parts), str([a['size'] for a in parts]))
    # verify SHA256SUMS against remote asset digests
    outdir = ctx['env']['OUT_DIR']
    sums = (Path(outdir) / '0-SHA256SUMS.txt').read_text(encoding='utf-8').splitlines()
    digest = {a['name']: a['digest'] for a in assets}
    bad = []
    for line in sums:
        h, n = line.split(None, 1)
        n = n.strip().lstrip('*')
        if digest.get(n) != 'sha256:' + h:
            bad.append(n)
    show('success: SHA256SUMS matches remote asset digests', not bad, str(bad))
    merged = hashlib.sha256()
    parts_local = sorted(Path(outdir).glob('0-part-*.zip'))
    for p in parts_local:
        merged.update(p.read_bytes())
    show('success: merged parts hash == summary archive_sha256', merged.hexdigest() == s['archive_sha256'], merged.hexdigest())
    # zip content check of merged archive
    import zipfile
    merged_path = ctx['case'] / 'merged.zip'
    with open(merged_path, 'wb') as fh:
        for p in parts_local:
            fh.write(p.read_bytes())
    z = zipfile.ZipFile(merged_path)
    names = z.namelist()
    show('success: zip excludes control files', not any(n.startswith('.github/') or n == 'savesync-archive-seq.txt' or n.startswith('.git/') for n in names), str(names[:8]))
    show('success: zip has expected files', 'level.dat' in names and 'region/r.1.0.mca' in names and 'sub dir/涓枃 鏂囦欢.txt' in names and '.gitignore' in names, str(names))
    show('success: zip integrity (testzip)', z.testzip() is None)
    notes = r.get('notes') or r.get('body', '')
    for needle in [ctx['tag'], ctx['c'], 'archive_seq', 'SaveSync 娴嬭瘯=1', 'copy /b', 'cat 0-part-*.zip > merged.zip', 'voxy', 'SHA-256', 'savesync-archive-seq.txt']:
        show('success: notes contains %r' % needle, needle in notes)
    show('success: notes has part rows', all(f'0-part-{i:03d}.zip' in notes for i in range(1, len(parts) + 1)))
    show('success: summary assets match', s['asset_count'] == len(assets) and s['tag_sha'] == ctx['c'] and s['release_draft'] is False, json.dumps({k: s[k] for k in ('asset_count', 'tag_sha', 'release_draft', 'elapsed_seconds', 'package_seconds', 'upload_seconds')}))
    show('success: fallback cleanup printed committed no-op', any('nothing to clean' in x['stdout'] for x in ctx['results'] if x['step'] == 3))
    # run an extra time: tag exists -> validation refuses
    ctx2 = dict(ctx); ctx2['results'] = []
    run_steps(ctx2, only=[0])
    dump_logs(ctx2)
    show('success: rerun same tag refused before side effects', ctx2['results'][0]['rc'] != 0 and 'already exists' in (ctx2['results'][0]['stdout'] + ctx2['results'][0]['stderr']), last_log(ctx2)[:500])
    show('success: rerun left single release', len(releases(ctx)) == 1)


# ---------------------------------------------------------------- case 2: upload failure -> cleanup draft
def case_fail_upload():
    ctx = setup('fail_upload', big=3 * 1024 * 1024, part_mib=1)
    run_steps(ctx, extra={'MOCK_FAIL_UPLOAD_AFTER': '1'})
    dump_logs(ctx)
    rels = releases(ctx)
    txt = '\n'.join(x['stdout'] + x['stderr'] for x in ctx['results'])
    show('fail_upload: job failed', ctx['results'][0]['rc'] == 0 and any(r['rc'] != 0 for r in ctx['results']), '')
    show('fail_upload: no release remains', releases(ctx) == [], str([r['tag_name'] for r in rels]))
    show('fail_upload: no tag remains', tag_sha(ctx) is None, str(tag_sha(ctx)))
    show('fail_upload: cleanup verified message', 'cleanup verified: no release and no tag remain' in txt)
    show('fail_upload: fallback always() ran', any(x['step'] == 3 for x in ctx['results']))


# ---------------------------------------------------------------- case 3: failure AFTER publish -> cleanup published release + tag
def case_fail_after_publish():
    ctx = setup('fail_after_publish', big=3 * 1024 * 1024, part_mib=1)
    run_steps(ctx, extra={'MOCK_CORRUPT_AFTER_PUBLISH': '1'})
    dump_logs(ctx)
    txt = '\n'.join(x['stdout'] + x['stderr'] for x in ctx['results'])
    show('fail_after_publish: job failed', any(r['rc'] != 0 for r in ctx['results']))
    show('fail_after_publish: published release deleted', releases(ctx) == [], str([(r['tag_name'], r['draft']) for r in releases(ctx)]))
    show('fail_after_publish: tag deleted', tag_sha(ctx) is None, str(tag_sha(ctx)))
    show('fail_after_publish: cleanup verified message', 'cleanup verified: no release and no tag remain' in txt, txt[-400:])


# ---------------------------------------------------------------- case 4: PATCH failure -> draft cleanup
def case_fail_patch():
    ctx = setup('fail_patch', big=1 * 1024 * 1024, part_mib=5)
    run_steps(ctx, extra={'MOCK_FAIL_PATCH': '1'})
    dump_logs(ctx)
    txt = '\n'.join(x['stdout'] + x['stderr'] for x in ctx['results'])
    show('fail_patch: job failed', any(r['rc'] != 0 for r in ctx['results']))
    show('fail_patch: draft release deleted', releases(ctx) == [], str([(r['tag_name'], r['draft']) for r in releases(ctx)]))
    show('fail_patch: no tag', tag_sha(ctx) is None)
    show('fail_patch: cleanup verified message', 'cleanup verified: no release and no tag remain' in txt)


# ---------------------------------------------------------------- validation failures (prep only)
def expect_prep_fail(name, mutate, needle, **kw):
    ctx = setup(name, big=64 * 1024, **kw)
    before = ref_names(ctx)
    mutate(ctx)
    run_steps(ctx, only=[0])
    dump_logs(ctx)
    txt = ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']
    ok = ctx['results'][0]['rc'] != 0 and needle in txt and ref_names(ctx) == before and releases(ctx) == []
    show('validate %s: rejected (%s)' % (name, needle), ok, '' if ok else txt[-700:])
    return ctx


def main():
    case_success()
    case_fail_upload()
    case_fail_after_publish()
    case_fail_patch()

    expect_prep_fail('v_sha', lambda c: c.update(c='abc123'), 'invalid target_sha')
    # for mutating env-like inputs, rebuild ctx env by patching key in setup args:
    # (handled below with explicit contexts)
    ctx = setup('v_part2000', big=64 * 1024, part_mib=2000)
    run_steps(ctx, only=[0]); dump_logs(ctx)
    txt = ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']
    show('validate part_mib=2000 rejected', ctx['results'][0]['rc'] != 0 and '2000' in txt and 'rejected' in txt and releases(ctx) == [], txt[-500:])

    ctx = setup('v_part0', big=64 * 1024, part_mib=0)
    run_steps(ctx, only=[0]); dump_logs(ctx)
    show('validate part_mib=0 rejected', ctx['results'][0]['rc'] != 0 and 'invalid part_mib' in (ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']))

    ctx = setup('v_tag_seq', big=64 * 1024)
    ctx['tag'] = f"test-vtag-7-{ctx['c']}-SaveSync-2026-12-30-21.05"
    run_steps(ctx, only=[0]); dump_logs(ctx)
    show('validate tag seq mismatch rejected', ctx['results'][0]['rc'] != 0 and 'does not match archive_seq' in (ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']))

    ctx = setup('v_tag_bad', big=64 * 1024)
    ctx['tag'] = 'not-a-valid-tag'
    run_steps(ctx, only=[0]); dump_logs(ctx)
    show('validate malformed tag rejected', ctx['results'][0]['rc'] != 0 and 'invalid tag_name' in (ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']))

    ctx = setup('v_tag_existing', big=64 * 1024)
    import subprocess as sp
    run([GIT_EXE, '--git-dir', win(ctx['remote']), 'update-ref', 'refs/tags/' + ctx['tag'], ctx['c']])
    run_steps(ctx, only=[0]); dump_logs(ctx)
    txt = ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']
    show('validate existing tag rejected', ctx['results'][0]['rc'] != 0 and 'tag already exists' in txt and releases(ctx) == [], txt[-500:])

    # source_ref points elsewhere (to main tip)
    ctx = setup('v_ref_mismatch', big=64 * 1024)
    run([GIT_EXE, '--git-dir', win(ctx['remote']), 'update-ref', ctx['source_ref'], ctx['main_sha']])
    run_steps(ctx, only=[0]); dump_logs(ctx)
    txt = ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']
    show('validate source_ref != target rejected', ctx['results'][0]['rc'] != 0 and 'not to target_sha' in txt, txt[-500:])

    # source_ref missing
    ctx = setup('v_ref_missing', big=64 * 1024)
    run([GIT_EXE, '--git-dir', win(ctx['remote']), 'update-ref', '-d', ctx['source_ref']])
    run_steps(ctx, only=[0]); dump_logs(ctx)
    txt = ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']
    show('validate missing source_ref rejected', ctx['results'][0]['rc'] != 0 and 'does not exist on remote' in txt, txt[-500:])

    # non-root target (parent=main)
    ctx = setup('v_nonroot', big=64 * 1024, c_parent=True)
    run_steps(ctx, only=[0]); dump_logs(ctx)
    txt = ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']
    show('validate non-root target rejected', ctx['results'][0]['rc'] != 0 and 'root commit' in txt, txt[-500:])

    # missing workflow in C
    ctx = setup('v_no_wf', big=64 * 1024, with_wf=False)
    run_steps(ctx, only=[0]); dump_logs(ctx)
    txt = ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']
    show('validate C missing workflow rejected', ctx['results'][0]['rc'] != 0 and 'missing .github/workflows/savesync-archive.yml' in txt, txt[-500:])

    # seq file wrong value
    ctx = setup('v_seq_bad', big=64 * 1024, seq_in_c=5)
    run_steps(ctx, only=[0]); dump_logs(ctx)
    txt = ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']
    show('validate C seq value mismatch rejected', ctx['results'][0]['rc'] != 0 and 'expected 1' in txt, txt[-500:])

    # missing seq file
    ctx = setup('v_seq_missing', big=64 * 1024, with_seq_in_c=False)
    run_steps(ctx, only=[0]); dump_logs(ctx)
    txt = ctx['results'][0]['stdout'] + ctx['results'][0]['stderr']
    show('validate C missing seq file rejected', ctx['results'][0]['rc'] != 0 and 'missing savesync-archive-seq.txt' in txt, txt[-500:])

    # unicode user in tag + canonical (non-test-prefixed) tag
    ctx = setup('v_unicode', big=2 * 1024 * 1024, part_mib=1,
                tag=None, requester='鐜╁ "Alice" <a@b>')
    ctx['tag'] = f"0-{ctx['c']}-娴嬭瘯鐢ㄦ埛-2026-12-30-21.05"
    run_steps(ctx)
    dump_logs(ctx)
    ok = all(r['rc'] == 0 for r in ctx['results'])
    show('unicode: canonical tag with unicode user + requester special chars succeeds', ok, '' if ok else last_log(ctx)[:1500])
    if ok:
        s = summary(ctx)
        show('unicode: tag -> C and published', tag_sha(ctx) == ctx['c'] and s['release_draft'] is False and s['tag'] == ctx['tag'])
        show('unicode: >=2 parts 0-part-00N', s['part_count'] >= 2 and all(a['name'].startswith('0-part-') for a in s['assets'] if a['name'].endswith('.zip')), str([a['name'] for a in s['assets']]))

    import driver as _d
    print('\nFAILURES:', _d.FAILURES)
    sys.exit(1 if _d.FAILURES else 0)


if __name__ == '__main__':
    main()
