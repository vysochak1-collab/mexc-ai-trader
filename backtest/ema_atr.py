"""Програма з різними EMA й ATR (звіт v28.14). Запуск: python3 ema_atr.py <папка з real.bin і зібраним sim> [v13]
Без другого слова рахує на правилах v28.14, зі словом v13 на правилах v28.13 (так пораховано карту, показану в чаті)."""
import re, subprocess, sys
from concurrent.futures import ThreadPoolExecutor
W = (sys.argv[1] if len(sys.argv) > 1 else '.').rstrip('/') + '/'
P = 'win1d=499 win1da=149 brstrict=1 vault=1 fundmk=1 hwmshift=1 spskip=2 s1risk=1.364 c4risk=.909 '
if 'v13' not in sys.argv[2:]: P += 'c4at=2.4 c4atmax=4.5 slpt=3 slky=1 slh0=0 slh1=8 '
RX = re.compile(r'EQ (\d+) MDD\s*([\d.]+)% Sh(-?[\d.]+)')
ALL, LAST2 = (447072, 499656), (482136, 499656)

def run(variants, span):
    parts = [variants[:len(variants) // 2], variants[len(variants) // 2:]]
    def one(vs):
        text = ''.join(f'v start={span[0]} end={span[1]} label=0 {P}{v}\n' for v in vs)
        out = subprocess.run([W + 'sim', W + 'real.bin'], input=text, text=True, capture_output=True).stdout
        return [tuple(map(float, RX.search(l).groups())) for l in out.splitlines() if 'EQ ' in l]
    with ThreadPoolExecutor(2) as ex: return sum(ex.map(one, parts), [])

E, A = (10, 20, 30, 40, 50, 60, 80, 100), (5, 7, 10, 14, 20, 28, 42)
everywhere = [f'win4=400 emaf={e} emaalt={e} e4s1={e} e4c4={e} e1f={e} a4s1={a} a4sq={a} a4c4={a} tratr={a} a1f={a}' for e in E for a in A]
full, last = run(everywhere, ALL), run(everywhere, LAST2)
for title, f in (('Гроші 2021-2026, тис. $', lambda i: full[i][0] / 1000), ('Найбільша просадка, %', lambda i: full[i][1]), ('Гроші 2025-2026, тис. $', lambda i: last[i][0] / 1000)):
    print(f'\n{title}\n EMA\\ATR' + ''.join(f'{a:8}' for a in A))
    for i, e in enumerate(E): print(f'{e:8}' + ''.join(f'{f(i * len(A) + j):8.1f}' for j in range(len(A))))

PLACES = [
    ('EMA50 біткоїна на дні', 'emaf', (20, 40, 45, 55, 60, 100)), ('EMA200 біткоїна на дні', 'emas', (100, 150, 300)),
    ('EMA50 монети на 4H у S1', 'e4s1', (20, 30, 75, 100)), ('EMA50 монети на 4H у C4', 'e4c4', (10, 30, 100, 200)), ('EMA50 монет для вибору в Спот', 'emaalt', (20, 100)),
    ('EMA25 виходу монет зі Споту', 'emax', (8, 15, 30, 40)), ('Стоп S1, x ATR14', 'sl', (1.0, 1.3, 1.6, 2.0)), ('Стоп S1, період ATR', 'a4s1', (7, 28)),
    ('Трейлінг S1, x ATR14', 'trail', (2.0, 2.4, 3.0)), ('Трейлінг S1, період ATR', 'tratr', (7, 28)), ('Стоп C4, x ATR14', 'c4sl', (1.5, 1.75, 2.5)), ('Стоп C4, період ATR', 'a4c4', (7, 28)),
    ('Спокій перед входом S1, період ATR', 'a4sq', (28, 60, 80, 120)), ('Фільтр входу S1, період ATR 1H', 'a1f', (7, 28))]
one = [''] + [f'{k}={x}' for _, k, xs in PLACES for x in xs] + ['e1f=20 e1s=50', 'e1f=100 e1s=300']
res = dict(zip(one, run(one, ALL))); show = lambda v: f'{res[v][0] / 1000:.0f} ({res[v][1]:.0f}%)'
print(f'\nПо одному місцю, тис. $ (просадка). Зараз {show("")}')
for name, k, xs in PLACES: print(f'{name:38}' + ', '.join(f'{x}: {show(f"{k}={x}")}' for x in xs))
print(f'{"EMA50/200 біткоїна на 1H, пауза S1":38}' + f'20/50: {show("e1f=20 e1s=50")}, 100/300: {show("e1f=100 e1s=300")}')
