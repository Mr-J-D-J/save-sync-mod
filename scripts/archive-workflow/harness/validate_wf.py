import sys, os, re, subprocess, tempfile
sys.path.insert(0, r'D:\savesync-work\pylibs')
import yaml

WF = r'E:\JavaProjects\save-sync-mod\scripts\archive-workflow\savesync-archive.yml'
raw = open(WF, 'rb').read()
assert b'\r' not in raw, 'CRLF found'
assert b'\t' not in raw, 'TAB found in YAML'
doc = yaml.safe_load(raw.decode('utf-8'))
print('top keys:', list(doc.keys()))
print('name:', doc['name'])
print('run-name:', doc['run-name'])
on = doc.get('on', doc.get(True))
print('on keys:', list(on.keys()))
inp = on['workflow_dispatch']['inputs']
for k, v in inp.items():
    print('  input', k, '-> required=%s type=%s default=%r' % (v.get('required'), v.get('type'), v.get('default')))
print('permissions:', doc['permissions'])
print('concurrency:', doc.get('concurrency'))
job = doc['jobs']['archive']
print('runs-on:', job['runs-on'], 'timeout-minutes:', job.get('timeout-minutes'))
print('job env keys:', list(job['env'].keys()))
ok = True
for i, st in enumerate(job['steps']):
    print('step %d: %s%s' % (i + 1, st['name'], ' [uses=%s]' % st['uses'] if 'uses' in st else ''))
    if 'run' in st:
        run = st['run']
        if '${{' in run:
            print('  !! ${{ found in run block'); ok = False
        d = tempfile.mkdtemp(prefix='wfchk_')
        f = os.path.join(d, 'step%d.sh' % (i + 1))
        open(f, 'w', encoding='utf-8', newline='\n').write(run)
        r = subprocess.run(['D:\\git2_54\\Git\\bin\\bash.exe', '-n', f.replace('\\', '/')], capture_output=True, text=True)
        print('  bash -n rc=%d %s' % (r.returncode, r.stderr.strip()[:500]))
        if r.returncode != 0:
            ok = False
        # extract embedded heredoc scripts
        if 'CLEANUP_EOF' in run:
            m = re.search(r"<<'CLEANUP_EOF'\n(.*?)\nCLEANUP_EOF", run, re.S)
            c = m.group(1)
            cf = os.path.join(d, 'cleanup.sh')
            open(cf, 'w', encoding='utf-8', newline='\n').write(c + '\n')
            r = subprocess.run(['D:\\git2_54\\Git\\bin\\bash.exe', '-n', cf.replace('\\', '/')], capture_output=True, text=True)
            print('  cleanup.sh bash -n rc=%d %s' % (r.returncode, r.stderr.strip()[:500]))
            if r.returncode != 0:
                ok = False
            open(r'D:\savesync-work\cleanup-extracted.sh', 'w', encoding='utf-8', newline='\n').write(c + '\n')
        if 'VERIFY_EOF' in run:
            m = re.search(r"<<'VERIFY_EOF'\n(.*?)\nVERIFY_EOF", run, re.S)
            v = m.group(1)
            vf = os.path.join(d, 'verify.py')
            open(vf, 'w', encoding='utf-8', newline='\n').write(v + '\n')
            r = subprocess.run([r'D:\Python311\python.exe', '-m', 'py_compile', vf], capture_output=True, text=True)
            print('  verify.py py_compile rc=%d %s' % (r.returncode, r.stderr.strip()[:500]))
            if r.returncode != 0:
                ok = False
            open(r'D:\savesync-work\verify-assets-extracted.py', 'w', encoding='utf-8', newline='\n').write(v + '\n')
        if "<<'PY'" in run:
            for j, m in enumerate(re.finditer(r"<<'PY'\n(.*?)\n\s*PY\s*\n", run, re.S)):
                p = m.group(1)
                # strip the leading YAML-stripped indentation already removed
                pf = os.path.join(d, 'inline%d.py' % j)
                open(pf, 'w', encoding='utf-8', newline='\n').write(p + '\n')
                r = subprocess.run([r'D:\Python311\python.exe', '-m', 'py_compile', pf], capture_output=True, text=True)
                print('  inline py#%d py_compile rc=%d %s' % (j, r.returncode, r.stderr.strip()[:800]))
                if r.returncode != 0:
                    ok = False
print('RESULT:', 'OK' if ok else 'PROBLEMS')
sys.exit(0 if ok else 1)
