"""Реінвест вкладки «Акції»: депозит змінюється раз на місяць, як у програмі (CapitalRules.kt).
Запуск: python3 reinvest.py d.bin 1 20050101    (1 = акції S&P 500 по днях, 2 = список MEXC; далі дата початку). Потрібен зібраний ./stocks."""
import csv, os, subprocess, sys, tempfile
import numpy as np


def trades(data, uni, seed):
    """[(відкрито, закрито, результат угоди, частка депозиту)]"""
    d = tempfile.mkdtemp(); subprocess.run([os.path.abspath('stocks'), os.path.abspath(data), f'uni={uni}', f'seed={seed}', 'trades=1'], cwd=d, capture_output=True, check=True)
    return [(int(r['opened']), int(r['closed']), float(r['pnl_pct']) / 100, float(r['size_pct']) / 100) for r in csv.DictReader(open(d + '/trades.csv'))]


def money(T, start, share=.4, back=.7, reinvest=True, dep=1000.):
    """share: частка нового прибутку, що лишається в роботі; back: частка Сейфу, що повертається 1 січня.
    Повертає {рік: (у роботі, у Сейфі)} на 31 грудня і найбільше падіння суми по закритих угодах."""
    T = [t for t in T if t[0] >= start]; ev = sorted([(t[0], 0, k) for k, t in enumerate(T)] + [(t[1], 1, k) for k, t in enumerate(T)]); ev.append((ev[-1][0] // 10000 * 10000 + 10101, 2, 0))
    work, safe, mark, month, size, years, cur, top, fall = dep, 0., dep, 0., {}, {}, None, dep, 0.
    for day, kind, k in ev:
        while cur is not None and cur != day // 100:
            if not reinvest: safe += month          # прибуток відкладається, у роботі завжди той самий депозит
            else:
                e = max(10., work + month); extra = max(0., e - mark) * (1 - share); work = e - extra; safe += extra; mark = max(mark, work)
            month = 0.; y, m = divmod(cur, 100); cur = y * 100 + m + 1 if m < 12 else y * 100 + 101
            if m == 12:
                years[y] = (work, safe)
                if reinvest: move = safe * back; safe -= move; work += move; mark += move
        cur = day // 100
        if kind == 0: size[k] = work * T[k][3]
        elif kind == 1: month += size[k] * T[k][2]
        top = max(top, work + safe + month); fall = max(fall, 1 - (work + safe + month) / top)
    return years, fall * 100


if __name__ == '__main__':
    A = [trades(sys.argv[1], sys.argv[2], s) for s in range(1, 11)]; start = int(sys.argv[3]) if len(sys.argv) > 3 else 20050101
    for name, kw in (('Без реінвесту', dict(reinvest=False)), ('Як у крипто: 40 % у роботу, 60 % у Сейф, 1 січня назад 70 %', {}), ('Реінвест 100 %', dict(share=1., back=0.))):
        R = [money(T, start, **kw) for T in A]; Y = sorted(R[0][0]); q = lambda y, i: np.median([r[0][y][i] for r in R]); total = [sum(r[0][Y[-1]]) for r in R]
        print(f'{name}: ${np.median(total):,.0f} (у роботі {q(Y[-1], 0):,.0f}, відкладено {q(Y[-1], 1):,.0f}), від {min(total):,.0f} до {max(total):,.0f}, падіння {np.median([r[1] for r in R]):.1f} %')
        print('   ' + ', '.join(f'{y}: {np.median([sum(r[0][y]) for r in R]):,.0f}' for y in Y))
