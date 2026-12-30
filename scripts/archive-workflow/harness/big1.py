#!/usr/bin/env python3
"""Build a C_test on top of the FULL main snapshot via GitHub Git Data API (no blob downloads),
push it to refs/savesync-archive/test-big1 and save state-big1.json for dispatch/verify/download/cleanup."""
import json, sys, time, uuid
sys.path.insert(0, r'D:\savesync-work\real')
import wf_test as w

NAME = 'big1'
_, ref = w.api('GET', '/repos/%s/git/ref/heads/main' % w.REPO)
main_sha = ref['object']['sha']
_, mc = w.api('GET', '/repos/%s/git/commits/%s' % (w.REPO, main_sha))
main_tree = mc['tree']['sha']
tmpl_blob = w.git('hash-object', str(w.TEMPLATE)).stdout.strip()
_, seqblob = w.api('POST', '/repos/%s/git/blobs' % w.REPO, body={'content': '1\n', 'encoding': 'utf-8'})
_, newtree = w.api('POST', '/repos/%s/git/trees' % w.REPO, body={'base_tree': main_tree, 'tree': [
    {'path': 'savesync-archive-seq.txt', 'mode': '100644', 'type': 'blob', 'sha': seqblob['sha']}]})
_, commit = w.api('POST', '/repos/%s/git/commits' % w.REPO, body={'message': 'SaveSync archive snapshot test big1', 'tree': newtree['sha'], 'parents': []})
c = commit['sha']
print('[big1] main=%s main_tree=%s new_tree=%s seq_blob=%s C=%s' % (main_sha, main_tree, newtree['sha'], seqblob['sha'], c))
_, vc = w.api('GET', '/repos/%s/git/commits/%s' % (w.REPO, c))
assert vc['tree']['sha'] == newtree['sha'] and vc['parents'] == [], vc
_, vt = w.api('GET', '/repos/%s/git/trees/%s?recursive=1' % (w.REPO, newtree['sha']))
entries = vt['tree']
seq_e = [e for e in entries if e['path'] == 'savesync-archive-seq.txt']
wf_e = [e for e in entries if e['path'] == '.github/workflows/savesync-archive.yml']
print('[big1] recursive tree entries=%d truncated=%s seq=%s wf=%s' % (len(entries), vt.get('truncated'), seq_e[:1], wf_e[:1]))
blobs = [e for e in entries if e['type'] == 'blob']; print('[big1] blobs=%d trees=%d' % (len(blobs), len(entries) - len(blobs))); assert len(blobs) == 4233 and not vt.get('truncated')
assert seq_e and seq_e[0]['sha'] == seqblob['sha'] and wf_e and wf_e[0]['sha'] == tmpl_blob
_, newref = w.api('POST', '/repos/%s/git/refs' % w.REPO, body={'ref': 'refs/savesync-archive/test-big1', 'sha': c})
print('[big1] temp ref created:', newref['ref'], newref['object']['sha'])
_, branches = w.api('GET', '/repos/%s/branches?per_page=100' % w.REPO)
now = time.strftime('%Y-%m-%d-%H.%M')
tag = 'test-big1-0-%s-SaveSync-%s' % (c, now)
st = dict(name=NAME, repo=w.REPO, main_sha=main_sha, base_branch='main', base_sha=main_sha, c_sha=c, tree=newtree['sha'],
          archive_seq=0, branches_before={b['name']: b['commit']['sha'] for b in branches},
          source_ref='refs/savesync-archive/test-big1', run_id=str(uuid.uuid4()), part_mib=64,
          requester='SaveSync', tag=tag, build_time_utc=time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
          build_method='GitHub Git Data API: base_tree=main root tree + savesync-archive-seq.txt=1; root commit; temp ref via API')
w.save_state(NAME, st)
print('[big1] state saved:', w.state_path(NAME))
print('[big1] tag:', tag)
