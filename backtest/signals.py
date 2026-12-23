"""Розбір сигналів v28.13: чи можна наперед відрізнити виграш від програшу.
Кожен сигнал S1 і C4 рахується окремою угодою (без обмеження слотів), у «своїй» фазі ринку та в інших фазах.

Запуск:  python3 signals.py <папка з real.bin і зібраним sim>
Крок 1:  sim видає всі сигнали; feat.py рахує ознаки на момент входу.
Крок 2:  для кожної ознаки розмір угоди слідує за її рангом усередині року (0,6–1,4). Напрям обирається лише на угодах
         2021–2024 своєї фази; 2025–2026 та сигнали інших фаз тільки перевіряють. p рахується по тижневих блоках."""
import os, subprocess, sys
import numpy as np, pandas as pd
W = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else '.') + '/'
P = 'win1d=499 win1da=149 brstrict=1 vault=1 fundmk=1 hwmshift=1 spskip=2 '
START, END, SPLIT = 447072, 499656, 482136

def sim(args):
    subprocess.run([W + 'sim', 'real.bin'], input=f'x start={START} end={END} label=0 trades=1 daily=1 {P}{args}\n', text=True, cwd=W, stdout=subprocess.DEVNULL, check=True)
    return pd.read_csv(W + 'trades.csv'), pd.read_csv(W + 'daily.csv', header=None).drop_duplicates(0).set_index(0)

def btc_range(b1h):
    """Денний хід BTC: ATR14 за Вайлдером у % ціни, остання закрита доба."""
    t0, a, _ = b1h; k = (24 - t0 % 24) % 24; n = (a.shape[1] - k) // 24; x = a[:, k:k + n * 24].reshape(6, n, 24)
    h, l, c = np.nanmax(x[1], 1), np.nanmin(x[2], 1), x[3][:, -1]; pc = np.r_[c[0], c[:-1]]
    tr = np.maximum(h - l, np.maximum(abs(h - pc), abs(l - pc))); return pd.Series(pd.Series(tr).ewm(alpha=1 / 14, adjust=False).mean().values / c * 100, index=(t0 + k) // 24 + np.arange(n) + 1)

if __name__ == '__main__':
    os.environ['BT'] = W; sys.path.insert(0, os.path.dirname(os.path.abspath(__file__))); import feat
    many = 'slots=60 pereng=60 dtarget=9999 dailycap=0 guard=1 spot=0 '; _, day = sim(''); rng = np.random.default_rng(7); atr = btc_range(feat.S['BTCUSDT'])
    for eng, force, phase in (('S1', 1, 1), ('C4', 2, 2)):
        t, _ = sim(f'force={force} {many}'); t = t[t.eng == eng].reset_index(drop=True); Z = feat.feats(t, eng); d = Z.h0 // 24
        Z['btc_range_pct'] = atr.reindex(d).values; Z['own'] = day[2].reindex(d).values == phase; Z['yr'] = pd.to_datetime(Z.h0 * 3600, unit='s').dt.year; Z = Z[Z.own | (day[4].reindex(d).values < 65)]
        out = []
        for c in [c for c in Z.columns if c not in ('R', 'h0', 'sym', 'why', 'hold', 'MFE', 'MAE', 'own', 'yr', 'hour', 'weekday') and not c.startswith('P')]:
            q = Z[np.isfinite(Z[c])]
            if len(q) < .85 * len(Z): continue
            g = q.groupby(['own', 'yr']); w = .8 * (g[c].rank(pct=True) - .5); w -= w.groupby([q.own, q.yr]).transform('mean'); r = q.R.clip(-1.3, 15)
            up, dn = (np.log1p(.02 * (1 + s * w) * r) - np.log1p(.02 * r) for s in (1, -1)); first = q.own & (q.h0 < SPLIT); s = 1 if up[first].sum() >= dn[first].sum() else -1; x = up if s > 0 else dn
            _, inv = np.unique((q.h0 // 168)[~first], return_inverse=True); b = np.bincount(inv, x[~first]); p = np.mean(b[rng.integers(0, len(b), (4000, len(b)))].sum(1) <= 0)
            out.append((c, 'більше' if s > 0 else 'менше', *(x[m].mean() * 100 for m in (first, q.own & (q.h0 >= SPLIT), ~q.own & (q.h0 < SPLIT), ~q.own & (q.h0 >= SPLIT))), p, int((x.groupby(q.yr).sum() > 0).sum())))
        T = pd.DataFrame(out, columns=['ознака', 'краще, коли', 'своя фаза 21-24', 'своя 25-26', 'інші 21-24', 'інші 25-26', 'p', 'років краще']).sort_values('p')
        print(f'\n{eng}: сигналів {len(Z)}, ознак {len(T)}, з p<0,05: {(T.p < .05).sum()} (випадково було б {len(T) * .05:.0f})'); print(T.head(10).round(3).to_string(index=False))
        b = pd.cut(Z.btc_range_pct, [0, 2.5, 3.5, 99], labels=['до 2,5%', '2,5–3,5%', 'понад 3,5%'])
        print('За денним ходом BTC:'); print(Z.groupby([Z.own.map({True: 'своя фаза', False: 'інші фази'}), b], observed=True).R.agg(угод='size', виграшів=lambda v: 100 * (v > 0).mean(), середнє_R='mean').round(2).to_string())
