"""Дати квартальних звітів для stocks.c: форма 8-K, пункт 2.02 «результати кварталу», SEC EDGAR, з точним часом подання.
Пише rep.bin поруч із d.bin: unsigned char [N][n], 1 – сесія, у яку звіт уперше торгується (подано після 16:00 Нью-Йорка → наступна).
Запуск: python3 stocks_reports.py d.bin "назва або пошта для SEC" [скільки акцій, щоб спробувати]   (усі: близько 20 хвилин)
SEC просить називати себе в заголовку і робити не більше 10 запитів на секунду, тут 6: https://www.sec.gov/os/accessing-edgar-data"""
import bisect, datetime as D, json, os, sys, threading, time, urllib.request
from concurrent.futures import ThreadPoolExecutor
from zoneinfo import ZoneInfo
import numpy as np

CIK = 'https://raw.githubusercontent.com/jadchaar/sec-cik-mapper/main/mappings/stocks/ticker_to_cik.json'
CACHE, NY = 'stocks_reports_cache', ZoneInfo('America/New_York')
lock, last = threading.Lock(), [0.0]


def get(url):
    for k in range(4):
        with lock:
            time.sleep(max(0, last[0] + 0.16 - time.time())); last[0] = time.time()
        try:
            return json.loads(urllib.request.urlopen(urllib.request.Request(url, headers={'User-Agent': sys.argv[2]}), timeout=40).read())
        except urllib.error.HTTPError as e:
            if e.code == 404: return None
        except Exception:
            pass
        time.sleep(3 * (k + 1))
    raise SystemExit(f'немає відповіді: {url}')


def filings(t):
    """[(час подання, пункти)] усіх 8-K компанії з 2004 року."""
    f = f'{CACHE}/{t}.json'; cik = MAP.get(t) or MAP.get(t.replace('-', ''))
    if not os.path.exists(f):
        r = get(f'https://data.sec.gov/submissions/CIK{cik}.json') if cik else None
        if not r: return t, []
        parts = [r['filings']['recent']] + [get('https://data.sec.gov/submissions/' + g['name']) for g in r['filings']['files'] if g['filingTo'] >= '2004-08-01']
        json.dump(sorted((p['acceptanceDateTime'][i], p['items'][i]) for p in parts if p for i in range(len(p['form'])) if p['form'][i] == '8-K'), open(f, 'w'))
    return t, json.load(open(f))


raw = np.fromfile(sys.argv[1], np.uint8); n, N = (int(x) for x in np.frombuffer(raw[:8].tobytes(), np.int32)); cal = np.frombuffer(raw[8:8 + 4 * n].tobytes(), np.int32).tolist()
names = [raw[8 + 4 * n + 16 * j:][:16].tobytes().split(b'\0')[0].decode() for j in range(N)]
flags = np.frombuffer(raw[8 + 4 * n + 16 * N:][:4 * N].tobytes(), np.int32); stocks = [t for t, f in zip(names, flags) if f & 2]
if len(sys.argv) > 3: stocks = stocks[::max(1, len(stocks) // int(sys.argv[3]))]
MAP = get(CIK); os.makedirs(CACHE, exist_ok=True); R = np.zeros((N, n), np.uint8); known = 0
with ThreadPoolExecutor(4) as p:
    for t, k in p.map(filings, stocks):
        S = set()
        for at, items in k:
            if '2.02' not in items: continue
            z = D.datetime.fromisoformat(at.replace('Z', '+00:00')).astimezone(NY); i = bisect.bisect_left(cal, z.date().toordinal() + (z.hour >= 16))
            if at >= '2004-06-01' and i < n: S.add(i)
        if len(S) > 4: R[names.index(t), sorted(S)] = 1; known += 1
R.tofile(os.path.join(os.path.dirname(sys.argv[1]), 'rep.bin')); print(f'{known} компаній, {R.sum()} звітів')
