"""Runs std.html over the tree-construction tests of html5lib: run.py <tests> <work dir> <binary of trees.nv> [failures to show].

Left out: the cases that need scripts to run (#script-on), those about <selectedcontent>, and one whose input is empty.
The doctype line is not compared: the tree keeps a doctype as it was written.
"""
import sys, os, glob, subprocess, collections
src = sys.argv[1]; work = sys.argv[2]; binary = sys.argv[3]
os.makedirs(work, exist_ok=True)
cases = []
for f in sorted(glob.glob(os.path.join(src, '*.dat'))):
    text = open(f, encoding='utf-8', errors='surrogateescape', newline='').read()
    for block in ('\n' + text).split('\n#data\n')[1:]:
        if '#script-on' in block: continue
        ctx = block.split('\n#document-fragment\n')[1].split('\n')[0] if '#document-fragment' in block else ''
        if '\n#document\n' not in block: continue
        if block.startswith('\n#errors') or block.startswith('#errors'): continue   # a case whose input is empty
        low = block.split('\n#errors')[0].lower()
        if any(w in low for w in ('selectedcontent',)): continue
        data = block.split('\n#errors')[0]
        doc = block.split('\n#document\n', 1)[1].rstrip('\n')
        cases.append((os.path.basename(f), data, doc, ctx))
for i, (_, data, _, ctx) in enumerate(cases):
    open(os.path.join(work, f'{i}.ctx'), 'w').write(ctx)
    open(os.path.join(work, f'{i}.html'), 'w', encoding='utf-8', errors='surrogateescape', newline='').write(data)
out = subprocess.run([binary, work, str(len(cases))], capture_output=True).stdout.decode('utf-8', errors='replace')
got = {}
for part in out.split('\x01CASE ')[1:]:
    n, _, body = part.partition('\n')
    got[int(n)] = body.rstrip('\n')
def norm(t): return '\n'.join(l for l in t.split('\n') if not l.startswith('| <!DOCTYPE'))
ok = collections.Counter(); bad = collections.Counter(); fails = []
for i, (f, data, doc, ctx) in enumerate(cases):
    if norm(doc) == norm(got.get(i, '<none>')): ok[f] += 1
    else: bad[f] += 1; fails.append(i)
print('total', len(cases), 'ok', sum(ok.values()), 'wrong', sum(bad.values()))
for f in sorted(set(ok) | set(bad)): print(f'  {f:40} {ok[f]:4} ok {bad[f]:4} wrong')
for i in fails[:int(sys.argv[4]) if len(sys.argv) > 4 else 5]:
    f, data, doc, ctx = cases[i]
    print('=' * 60, f, i); print('[' + ctx + ']'); print(data); print('--- expected'); print(norm(doc)); print('--- got'); print(norm(got.get(i, '<none>')))
sys.exit(1 if fails else 0)
