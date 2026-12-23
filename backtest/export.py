import pandas as pd, numpy as np, struct, sys
b='/home/claude/'; H=3600
D=b+'d3y/mexc-data-3y-ua/data/'
r=pd.read_parquet(D+'candles_1h.parquet'); r['symbol']=r.symbol.astype(str)
e=pd.read_parquet(b+'early/mexc-early-data-2020-2023/candles_1h_early.parquet'); e['symbol']=e.symbol.astype(str)
real=pd.concat([e,r],ignore_index=True)[['symbol','t','open','high','low','close','vol_contracts','turnover_usd']].sort_values(['symbol','t'])
print('dups',real.duplicated(['symbol','t']).sum(), len(real), real.symbol.nunique())
fm=pd.read_parquet(D+'funding_mexc.parquet'); fb=pd.read_parquet(D+'funding_binance.parquet'); fe=pd.read_parquet(b+'early/mexc-early-data-2020-2023/funding_binance_proxy_early.parquet')
for x in (fm,fb,fe): x['symbol']=x.symbol.astype(str)
print(fb.t.min(),fe.t.max(),fm.t.min())
fe=fe.rename(columns={'interval_h':'cyc'}); fb=fb.rename(columns={'interval_h':'cyc'}); fm=fm.rename(columns={'cycle_h':'cyc'})
fb2=pd.concat([fe[fe.t<1701388800],fb[fb.t>=1701388800]])[['symbol','t','rate','cyc']]
first=fm.groupby('symbol').t.min()
fb2=fb2[fb2.t<fb2.symbol.map(first).fillna(1e12)]
fund=pd.concat([fb2,fm[['symbol','t','rate','cyc']]]).sort_values(['symbol','t'])
con=pd.read_csv(D+'mexc_contracts.csv').set_index('symbol').takerFeeRate.to_dict()
def write(path,c,f):
    syms=sorted(c.symbol.unique()); syms.remove('BTC_USDT'); syms=['BTC_USDT']+syms
    g=dict(tuple(c.groupby('symbol'))); gf=dict(tuple(f.groupby('symbol')))
    with open(path,'wb') as o:
        o.write(struct.pack('<i',len(syms)))
        for s in syms:
            x=g[s]; t0=int(x.t.min())//H; n=int(x.t.max())//H-t0+1
            a=np.full((6,n),np.nan,dtype='<f8'); i=(x.t.values//H-t0).astype(int)
            for k,cn in enumerate(['open','high','low','close','vol_contracts','turnover_usd']): a[k,i]=x[cn].values.astype(float)
            y=gf.get(s); m=0 if y is None else len(y)
            o.write(struct.pack('<24siiid',s.replace('_','').encode(),t0,n,m,float(con.get(s,0.0002))))
            o.write(a.tobytes())
            if m: o.write((y.t.values.astype(float)/H).astype('<f8').tobytes()); o.write(y.rate.values.astype('<f8').tobytes()); o.write(y.cyc.values.astype('<f8').tobytes())
    print(path,len(syms))
write(b+'work/real.bin',real,fund)
al={'FIL_USDT':'FILECOIN_USDT'}
S=1790812800
for i,v in enumerate(['variant_1_base_recovery','variant_2_sideways_bear','variant_3_bull_altseason'],1):
    d=pd.read_csv(b+f'd27/{v}/candles_1h.csv.gz'); f=pd.read_csv(b+f'd27/{v}/funding_8h.csv.gz').rename(columns={'cycle_h':'cyc'})
    write(b+f'work/v{i}only.bin',d,f)
    parts=[d]; miss=[]
    for s in d.symbol.unique():
        q=real[(real.symbol==al.get(s,s))&(real.t<S)&(real.t>=S-500*86400)].copy()
        if len(q)==0: miss.append(s); continue
        k=d[(d.symbol==s)].sort_values('t').open.iloc[0]/q.close.iloc[-1]
        for cn in ['open','high','low','close']: q[cn]*=k
        m=d[d.symbol==s].vol_contracts.iloc[:720].median()/max(q.vol_contracts.iloc[-720:].median(),1e-9)
        q['vol_contracts']*=m; q['symbol']=s; parts.append(q)
        if s=='BTC_USDT': print('BTC splice k',k)
    print('no history',miss)
    write(b+f'work/v{i}.bin',pd.concat(parts).sort_values(['symbol','t']),f)
