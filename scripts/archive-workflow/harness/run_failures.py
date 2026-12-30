import subprocess, sys, time, uuid, json
sys.path.insert(0, r'D:\savesync-work\real')
import wf_test as w

PY = r'D:\Python311\python.exe'
SCRIPT = r'D:\savesync-work\real\wf_test.py'
main_sha = w.api('GET', '/repos/%s/git/ref/heads/main' % w.REPO)[1]['object']['sha']
c = '56ba73227d091817e86a51fb9adca67d9de7fcdf'
now = time.strftime('%Y-%m-%d-%H.%M')

tag_a = 'test-fail-part2000-0-%s-SaveSync-%s' % (c, now)
tag_b = 'test-fail-badsource-0-%s-SaveSync-%s' % ('d' * 40, now)
cmds = [
    [PY, SCRIPT, 'failure', '--name', 'fail-part2000', '--tag', tag_a, '--target-sha', c,
     '--source-ref', 'refs/savesync-archive/test-small2', '--archive-seq', '0', '--part-mib', '2000',
     '--run-id', str(uuid.uuid4()), '--main-sha', main_sha, '--timeout', '600', '--interval', '5'],
    [PY, SCRIPT, 'failure', '--name', 'fail-badsource', '--tag', tag_b, '--target-sha', 'd' * 40,
     '--source-ref', 'refs/savesync-archive/test-nonexistent', '--archive-seq', '0', '--part-mib', '1800',
     '--run-id', str(uuid.uuid4()), '--main-sha', main_sha, '--timeout', '600', '--interval', '5'],
]
procs = [subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace') for cmd in cmds]
rc = 0
for p in procs:
    out, _ = p.communicate()
    print(out)
    if p.returncode != 0:
        rc = 1
print('launcher rc=', rc)
sys.exit(rc)
