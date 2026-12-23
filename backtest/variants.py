"""Таблиці звіту v28.12: поріг пропуску Споту, баланс ризику S1/C4, стійкість.
Запуск: python3 variants.py <папка з real.bin, v1.bin, v2.bin, v3.bin і зібраним sim>"""
import re, struct, subprocess, sys
import numpy as np
W = (sys.argv[1] if len(sys.argv) > 1 else '.').rstrip('/') + '/'
BASE = 'win1d=499 win1da=149 brstrict=1 vault=1 fundmk=1 hwmshift=1 '
FULL = (447072, 499656)

def run(f, period, variants, extra=''):
    text = ''.join(f'v{i} start={period[0]} end={period[1]} {BASE}{v} {extra}\n' for i, v in enumerate(variants))
    out = subprocess.run([W + 'sim', W + f], input=text, text=True, capture_output=True).stdout
    return [tuple(map(float, re.search(r'EQ (\d+) MDD\s*([\d.]+)% Sh(-?[\d.]+)', l).groups())) for l in out.splitlines() if 'EQ ' in l]

def table(title, names, variants):
    print('\n' + title + '\n' + f'{"":34}{"2021-26":>22}{"2025-26":>20}{"2027 v1":>18}{"v2":>18}{"v3":>18}')
    cols = [run('real.bin', FULL, variants), run('real.bin', (482136, 499656), variants)] + [run(f'v{k}.bin', (499656, 508416), variants) for k in (1, 2, 3)]
    for i, n in enumerate(names):
        print(f'{n:34}' + ' '.join(f'{c[i][0]:9.0f} {c[i][1]:4.1f}% {c[i][2]:4.2f}' for c in cols))

if __name__ == '__main__':
    print('Стовпці: капітал із $1000, просадка, Sharpe')
    table('Пропуск Споту', ['без правила', '3+ угоди C4 (у програмі)', '4+ угоди C4', '3+ -> половина Споту'], ['', 'spskip=2', 'spskip=3', 'spskip=2 skfrac=.5'])
    risk = [(1, 1), (1.25, .85), (1.25, 1), (1.5, .75)]
    var = [f'spskip=2 s1risk={a} c4risk={b}' for a, b in risk]
    table('Баланс ризику (частки від 2.2%)', [f'S1 x{a}, C4 x{b}' for a, b in risk], var)
    print('\nПрослизання x3:', run('real.bin', FULL, var, 'slipx=3'))
    f = open(W + 'real.bin', 'rb'); ns = struct.unpack('<i', f.read(4))[0]; blk = []
    for _ in range(ns):
        h = f.read(44); _, _, n, m, _ = struct.unpack('<24siiid', h); blk.append(h + f.read(48 * n + 24 * m))
    g = np.random.default_rng(5); better = np.zeros(len(var)); dd = np.zeros(len(var)); K = 16
    for _ in range(K):
        keep = [0] + [i for i in range(1, ns) if g.random() < .6]
        with open(W + 'half.bin', 'wb') as o:
            o.write(struct.pack('<i', len(keep)))
            for i in keep: o.write(blk[i])
        r = run('half.bin', FULL, var); better += [x[2] > r[0][2] for x in r]; dd += [x[1] <= r[0][1] + .05 for x in r]
    print('Випадкові 60% монет, 16 вибірок: кращий Sharpe', better / K, 'просадка не гірша', dd / K)
