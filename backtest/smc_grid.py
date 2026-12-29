"""«Ордерфлоу + BOS» на годинних свічках крипто з real.bin (його робить export.py): 324 варіанти правил на 40 монетах.
Запуск: gcc -O3 -march=native -o smc smc.c -lm && python3 smc_grid.py real.bin
Інші ринки: зробити такий самий вхідний файл (формат на початку smc.c) і передати його з таймфреймами в секундах і витратами на сторону:
python3 smc_grid.py usdcad15m.bin 14400 900 0.00008"""
import itertools, re, struct, subprocess, sys
import numpy as np

VAR = list(itertools.product((1, 2, 3), (1, 2, 3), ((0, 1), (.5, 1), (.5, 2)), (1, 2, 3), ((0, 1), (0, 2), (2, 1), (3, 1))))


def crypto(path, out, top=40):
    """40 монет із найбільшим обігом, у яких є хоча б 3000 годин історії."""
    f = open(path, 'rb'); L = []
    for _ in range(struct.unpack('<i', f.read(4))[0]):
        s, t0, n, m, fee = struct.unpack('<24siiid', f.read(44)); a = np.frombuffer(f.read(48 * n), '<f8').reshape(6, n); f.read(24 * m); ok = np.isfinite(a[:4]).all(0)
        if ok.sum() >= 3000: L.append((float(np.nanmedian(a[5])), s[:24], ((t0 + np.arange(n)) * 3600.)[ok], a[:4, ok]))
    L = sorted(L, key=lambda x: -x[0])[:top]
    with open(out, 'wb') as o:
        o.write(struct.pack('<i', len(L)))
        for _, s, t, a in L: o.write(s.ljust(24, b'\0') + struct.pack('<i', len(t)) + t.astype(np.float64).tobytes() + a.astype(np.float32).tobytes())


def run(path, htf, ltf, cost):
    """У рядку: угод, % виграшних, середнє в ризиках (R), PF, t, перша половина, друга половина."""
    q = '\n'.join(f'v htf={htf} ltf={ltf} cost={cost} kh={a} kl={b} zone={z[0]} inv={z[1]} entry={e} tp={t[0]} minrr={t[1]}' for a, b, z, e, t in VAR)
    return np.array([[float(x) for x in re.findall(r'=([-\d.]+)', l)] for l in subprocess.run(['./smc', path], input=q + '\n', capture_output=True, text=True).stdout.splitlines()])


def show(name, path, htf, ltf, cost):
    a, g = run(path, htf, ltf, cost), run(path, htf, ltf, 0); ok = a[:, 0] >= 60; ad = VAR.index((2, 2, (0, 1), 1, (0, 1))); A = a[ok]; b = np.argsort(-A[:, 5])[:10]
    print(f'{name}: у середньому {A[:, 2].mean():+.3f}R на угоду, без витрат {g[ok, 2].mean():+.3f}R; прибуткові в обох половинах {((A[:, 5] > 0) & (A[:, 6] > 0)).mean() * 100:.0f}% варіантів; '
          f'десять найкращих у першій половині {A[b, 5].mean():+.3f}R, вони ж у другій {A[b, 6].mean():+.3f}R; як у рекламі: {a[ad, 0]:.0f} угод, {a[ad, 1]:.0f}% виграшних, {a[ad, 2]:+.3f}R')


if len(sys.argv) > 4: show(sys.argv[1], sys.argv[1], *map(float, sys.argv[2:5]))
else:
    crypto(sys.argv[1], 'smc_crypto.bin'); show('Крипто, 40 монет, день + година', 'smc_crypto.bin', 86400, 3600, .0004); show('Крипто, 40 монет, 4 години + година', 'smc_crypto.bin', 14400, 3600, .0004)
