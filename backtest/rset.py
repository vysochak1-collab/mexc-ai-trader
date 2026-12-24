"""Стійкість варіанта: 40 випадкових наборів по 60% монет, порівняння з першим варіантом.
Запуск: python3 rset.py <папка з real.bin і зібраним sim> "<варіант 1>" "<варіант 2>" ...   (порожній рядок = програма v28.16)
Приклад: python3 rset.py /дані "" "trb=0 spsl=0 c4hold=1440 s1x=0" "c4at=0 c4atmax=99" "slpt=0"   (без правил для спаду, тобто v28.15; без ризику C4 за ATR; без нічних стопів)"""
import re, subprocess, sys
from concurrent.futures import ThreadPoolExecutor
import numpy as np
W = (sys.argv[1] if len(sys.argv) > 1 else '.').rstrip('/') + '/'
P = 'win1d=499 win1da=149 brstrict=1 vault=1 fundmk=1 hwmshift=1 spskip=2 s1risk=1.364 c4risk=.909 c4at=2.4 c4atmax=4.5 slpt=3 slky=1 slh0=0 slh1=8 sqzmin=3 brmin=2 trb=40 bdef=1 spsl=1 c4hold=720 s1x=2 '
RX = re.compile(r'EQ (\d+) MDD\s*([\d.]+)% Sh(-?[\d.]+)')

def run(sets, variants):
    text = ''.join(f'v start=447072 end=499656 label=0 cset={k} {P}{v}\n' for k in sets for v in variants)
    out = subprocess.run([W + 'sim', W + 'real.bin'], input=text, text=True, capture_output=True).stdout
    return np.array([list(map(float, RX.search(l).groups())) for l in out.splitlines() if 'EQ ' in l]).reshape(len(sets), len(variants), 3)

if __name__ == '__main__':
    V = sys.argv[2:] or ['', 'trb=0 spsl=0 c4hold=1440 s1x=0', 'c4at=0 c4atmax=99', 'slpt=0']
    full = run([0], V)[0]
    with ThreadPoolExecutor(2) as ex: R = np.concatenate(list(ex.map(run, (range(1, 21), range(21, 41)), (V, V))))
    print(f'{"":36}{"усі монети":>24} | 40 наборів: гроші (більше в), просадка (не гірша в; найгірше), Sharpe (кращий у)')
    for i, v in enumerate(V):
        m = R[:, i, 0] / R[:, 0, 0]; d = R[:, i, 1] - R[:, 0, 1]; s = R[:, i, 2] - R[:, 0, 2]
        print(f'{v or "v28.16":36}{full[i][0]:10.0f} {full[i][1]:5.1f}% {full[i][2]:5.2f} | x{np.median(m):.2f} ({(m > 1).sum()}), {np.median(d):+.1f} п.п. ({(d <= .05).sum()}; {d.max():+.1f}), {np.median(s):+.2f} ({(s > 0).sum()})')
