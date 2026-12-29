"""Дані для stocks.c: денні свічки акцій США з 2003 року (Yahoo Finance), список акцій на MEXC і склад S&P 500 по днях.
Склад S&P 500: https://github.com/fja05680/sp500, файл «S&P 500 Historical Components.csv».
Запуск: python3 stocks_data.py "S&P 500 Historical Components.csv" d.bin [скільки акцій, щоб спробувати]   (усі: 20–30 хвилин, 110 МБ)"""
import bisect, csv, datetime as D, json, os, sys, time, urllib.parse, urllib.request
from concurrent.futures import ThreadPoolExecutor
import numpy as np

UA = {'User-Agent': 'Mozilla/5.0'}
CACHE = 'stocks_cache'


def get(url, tries=5):
    for i in range(tries):
        try:
            return json.loads(urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=30).read())
        except urllib.error.HTTPError as e:
            if e.code in (400, 404): return None
        except Exception:
            pass
        time.sleep(1.5 * (i + 1))
    return None


def mexc():
    """Те саме, що StockApi.parseContracts у програмі: акції та фонди США, без Азії і pre-IPO."""
    out = set()
    for c in get('https://contract.mexc.com/api/v1/contract/detail')['data']:
        z = {x.lower().split('zone-')[-1] for x in c.get('conceptPlate') or []}
        if not c['symbol'].endswith('_USDT') or c.get('state') or not z & {'stock', 'usstocks', 'etf'} or z & {'jpstocks', 'hkstocks', 'twstocks', 'preipo'}: continue
        t = (c.get('displayNameEn') or c['symbol']).split(' ')[0].split('_')[0].upper()
        if len(t) > 5 and t.endswith('STOCK'): t = t[:-5]
        if t in ('BRKB', 'BFB'): t = t[:-1] + '-B'
        out.add(t)
    return out


def daily(t):
    f = f'{CACHE}/{t}.json'
    if not os.path.exists(f):
        r = get(f'https://query1.finance.yahoo.com/v8/finance/chart/{urllib.parse.quote(t)}?period1=1041379200&period2={int(time.time())}&interval=1d')
        r = ((r or {}).get('chart', {}).get('result') or [None])[0]
        if not r or 'timestamp' not in r: return t, None
        q = r['indicators']['quote'][0]
        json.dump(dict(day=[(D.datetime.fromtimestamp(x, D.timezone.utc) - D.timedelta(hours=5)).date().toordinal() for x in r['timestamp']],
                       bars=[q[k] for k in ('open', 'high', 'low', 'close', 'volume')], type=r['meta'].get('instrumentType'), cur=r['meta'].get('currency')), open(f, 'w'))
    return t, json.load(open(f))


members = [(D.date.fromisoformat(r[0]).toordinal(), {t.replace('.', '-') for t in r[1].split(',')}) for r in list(csv.reader(open(sys.argv[1])))[1:]]
on_mexc = mexc()
names = sorted(set().union(*(m for d, m in members if d >= D.date(2004, 6, 1).toordinal())) | on_mexc)
if len(sys.argv) > 3: names = names[::max(1, len(names) // int(sys.argv[3]))]
os.makedirs(CACHE, exist_ok=True)
with ThreadPoolExecutor(4) as p: H = {t: h for t, h in p.map(daily, sorted(set(names) | {'SPY'})) if h and h['cur'] == 'USD' and len(h['day']) > 20}
names = sorted(H)
cal = H['SPY']['day']; pos = {d: i for i, d in enumerate(cal)}; n, N = len(cal), len(names)
A = np.full((5, N, n), np.nan, np.float32); S = np.zeros((N, n), np.uint8); ds = [d for d, _ in members]
for j, t in enumerate(names):
    b = np.array([[np.nan if x is None else x for x in k] for k in H[t]['bars']], float); ok = np.isfinite(b[:4]).all(0)
    for k, d in enumerate(H[t]['day']):
        if ok[k] and d in pos: A[:, j, pos[d]] = b[:, k]
    for i, d in enumerate(cal): S[j, i] = t in members[max(0, bisect.bisect_right(ds, d) - 1)][1] and np.isfinite(A[3, j, i])
with open(sys.argv[2], 'wb') as f:
    np.array([n, N], np.int32).tofile(f); np.array(cal, np.int32).tofile(f)
    for t in names: f.write(t.encode()[:15].ljust(16, b'\0'))
    np.array([(t in on_mexc) | (H[t]['type'] == 'EQUITY') << 1 for t in names], np.int32).tofile(f)
    A.tofile(f); S.tofile(f)
print(f'{N} акцій і фондів, {n} днів, на MEXC {sum(t in on_mexc for t in names)}')
