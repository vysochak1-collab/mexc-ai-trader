"""Прибуток по роках для v28.15 і v28.16: гроші, просадка всередині року, угоди, внесок стратегій, старт кожного року з $1000.
Запуск: python3 years.py <папка з real.bin і зібраним sim>"""
import csv, re, subprocess, sys, tempfile
from datetime import datetime, timezone
W = (sys.argv[1] if len(sys.argv) > 1 else '.').rstrip('/') + '/'
OLD = 'win1d=499 win1da=149 brstrict=1 vault=1 fundmk=1 hwmshift=1 spskip=2 s1risk=1.364 c4risk=.909 c4at=2.4 c4atmax=4.5 slpt=3 slky=1 slh0=0 slh1=8 sqzmin=3 brmin=2 '
NEW = OLD + 'trb=40 bdef=1 spsl=1 c4hold=720 s1x=2 '
T = tempfile.mkdtemp()
hour = lambda y: int(datetime(y, 1, 1, tzinfo=timezone.utc).timestamp() // 3600)

def run(params, a, b):
    out = subprocess.run([W + 'sim', W + 'real.bin'], input=f'x start={a} end={b} label=0 trades=1 daily=1 {params}\n', text=True, capture_output=True, cwd=T).stdout
    rd = lambda n: list(csv.DictReader(open(f'{T}/{n}.csv')))
    days = [[float(x) for x in r] for r in csv.reader(open(T + '/daily.csv'))]
    return tuple(map(float, re.search(r'EQ (\d+) MDD\s*([\d.]+)', out).groups())), days, rd('trades'), rd('spot')

for name, params in (('v28.15', OLD), ('v28.16', NEW)):
    (_, dd), days, trades, spot = run(params, hour(2021), hour(2027)); prev = [1000.0, 0.0, 0.0, 0.0]
    print(f'\n{name}: найбільша просадка {dd}%, дані до {datetime.fromtimestamp(days[-1][0] * 86400, timezone.utc):%d.%m.%Y}')
    print('рік      старт    кінець   прибуток      %  просадка |       S1        C4      Спот | угод S1 C4 Спот | старт року з $1000')
    for y in range(2021, 2027):
        a, b = hour(y) // 24, hour(y + 1) // 24; seg = [r for r in days if a <= r[0] <= b]; end = seg[-1]; peak = fall = 0.0
        for r in seg: peak = max(peak, r[1]); fall = max(fall, 1 - r[1] / peak)
        n = [sum(t['eng'] == e and hour(y) <= int(t['h0']) < hour(y + 1) for t in trades) for e in ('S1', 'C4')]
        cyc = sum(hour(y) <= int(s['on']) < hour(y + 1) and float(s['base']) > 1 for s in spot); fresh = run(params, hour(y), hour(y + 1))[0]
        print(f'{y} {prev[0]:9.0f} {end[1]:9.0f} {end[1] - prev[0]:+10.0f} {(end[1] / prev[0] - 1) * 100:+6.0f} {fall * 100:8.1f}% | ' + ' '.join(f'{end[8 + i] - prev[i]:+9.0f}' for i in (1, 2, 3)) + f' | {n[0]:7d} {n[1]:2d} {cyc:4d} | {fresh[0]:7.0f} ({fresh[1]:.0f}%)')
        prev = [end[1], end[9], end[10], end[11]]
