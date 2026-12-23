import numpy as np,pandas as pd,struct,sys,os
W=os.path.abspath(os.environ.get('BT','.'))+'/' # папка з real.bin
def load(fn):
    f=open(W+fn,'rb'); ns=struct.unpack('<i',f.read(4))[0]; S={}
    for _ in range(ns):
        nm,t0,n,m,fee=struct.unpack('<24siiid',f.read(44)); a=np.frombuffer(f.read(48*n),'<f8').reshape(6,n); g=np.frombuffer(f.read(24*m),'<f8').reshape(3,m)
        S[nm.strip(b'\0').decode()]=(t0,a,g)
    return S
S=load('real.bin'); H0=440000; H1=499700; N=H1-H0
syms=list(S); idx={s:i for i,s in enumerate(syms)}
def grid(k):
    M=np.full((len(syms),N),np.nan)
    for i,s in enumerate(syms):
        t0,a,_=S[s]; lo=max(H0,t0); hi=min(H1,t0+a.shape[1])
        if hi>lo: M[i,lo-H0:hi-H0]=a[k,lo-t0:hi-t0]
    return M
O,HI,LO,C,V,Q=[grid(k) for k in range(6)]
Cf=pd.DataFrame(C.T).ffill(limit=48).values.T
Qs=pd.DataFrame(np.nan_to_num(Q).T).rolling(24).sum().values.T
def ema(x,n): return pd.Series(x).ewm(span=n,adjust=False).mean().values
b=Cf[0]
E1h50=ema(b,50);E1h200=ema(b,200)
# daily arrays
D0=(H0+23)//24; nd=(H1-D0*24)//24
def daily(M,f): return f(M[:,D0*24-H0:D0*24-H0+nd*24].reshape(len(syms),nd,24))
import warnings; warnings.filterwarnings('ignore')
dc=Cf[:,D0*24-H0+23:D0*24-H0+nd*24:24]; dh=daily(HI,lambda z:np.nanmax(z,2)); dl=daily(LO,lambda z:np.nanmin(z,2))
de50=pd.DataFrame(dc.T).ewm(span=50,adjust=False,min_periods=20).mean().values.T
de200=pd.DataFrame(dc.T).ewm(span=200,adjust=False,min_periods=100).mean().values.T
de25=pd.DataFrame(dc.T).ewm(span=25,adjust=False,min_periods=15).mean().values.T
dret=pd.DataFrame(dc.T).pct_change(fill_method=None).values.T
def lastfund(s,h):
    g=S[s][2]
    if g.shape[1]==0: return np.nan
    i=np.searchsorted(g[0],h,'right')-1
    return g[1,i]*1e4*8/max(g[2,i],1) if i>=0 else np.nan
def feats(t,eng):
    rows=[]
    for r in t.itertuples():
        i=idx[r.sym]; h=r.h0-H0; d=(r.h0//24)-1-D0; x={}
        c=Cf[i]; e=r.entry; dirn=1 if eng=='C4' else -1
        # btc regime
        x['btc_dist50']=(dc[0,d]/de50[0,d]-1)*100; x['btc_dist50_chg14']=x['btc_dist50']-(dc[0,d-14]/de50[0,d-14]-1)*100
        x['btc_e50_e200']=(de50[0,d]/de200[0,d]-1)*100; x['btc_e50_slope10']=(de50[0,d]/de50[0,d-10]-1)*100
        x['btc_vol20']=np.std(dret[0,d-19:d+1],ddof=1)*np.sqrt(365)*100
        for k in (4,24,72,168,720): x[f'btc_ret{k}h']=(b[h-1]/b[h-1-k]-1)*100
        x['btc_1h_dist50']=(b[h-1]/E1h50[h-1]-1)*100; x['btc_1h_dist200']=(b[h-1]/E1h200[h-1]-1)*100
        p=np.abs(np.diff(b[h-73:h])).sum(); x['btc_er72']=abs(b[h-1]-b[h-73])/p
        # days since btc crossed its 1D EMA50
        sg=np.sign(dc[0,:d+1]-de50[0,:d+1]); k=0
        while k<d and sg[d-k]==sg[d]: k+=1
        x['days_since_cross']=k
        # coin
        for k in (4,24,72,168,720): x[f'ret{k}h']=(c[h-1]/c[h-1-k]-1)*100
        x['rs24']=x['ret24h']-x['btc_ret24h']; x['rs168']=x['ret168h']-x['btc_ret168h']; x['rs720']=x['ret720h']-x['btc_ret720h']
        tr=np.nanmax([HI[i,h-14:h]-LO[i,h-14:h],np.abs(HI[i,h-14:h]-c[h-15:h-1]),np.abs(LO[i,h-14:h]-c[h-15:h-1])],axis=0); x['atr1h_pct']=np.nanmean(tr)/e*100
        o4=c[h-5]; rng=np.nanmax(HI[i,h-4:h])-np.nanmin(LO[i,h-4:h]); x['bar4_move_atr1h']=(c[h-1]-o4)/np.nanmean(tr); x['bar4_closepos']=(c[h-1]-np.nanmin(LO[i,h-4:h]))/max(rng,1e-12)
        x['d1_dist50']=(dc[i,d]/de50[i,d]-1)*100; x['d1_dist200']=(dc[i,d]/de200[i,d]-1)*100
        x['from_hi30d']=(c[h-1]/np.nanmax(HI[i,max(0,h-720):h])-1)*100; x['from_lo30d']=(c[h-1]/np.nanmin(LO[i,max(0,h-720):h])-1)*100
        x['log_tv24']=np.log10(max(Qs[i,h-1],1)); q=Qs[:,h-1]; x['vol_rank']=(q>q[i]).sum()+1
        x['tv_ratio7d']=Qs[i,h-1]/max(np.mean([Qs[i,h-1-24*j] for j in range(1,8)]),1)
        rb=np.diff(np.log(b[h-169:h])); rc=np.diff(np.log(c[h-169:h])); ok=np.isfinite(rc); x['corr168']=np.corrcoef(rb[ok],rc[ok])[0,1] if ok.sum()>50 else np.nan
        x['funding8h']=lastfund(r.sym,r.h0)
        # market
        liq=np.where(Qs[:,h-1]>=2e6)[0]; liq=liq[liq>0]; x['alts_ret24_med']=np.nanmedian(Cf[liq,h-1]/Cf[liq,h-25]-1)*100; x['alts_above50d']=np.nanmean(dc[liq,d]>de50[liq,d])*100; x['alts_new_low24']=np.nanmean(Cf[liq,h-1]<=np.nanmin(LO[liq,h-25:h-1],1))*100
        x['hour']=r.h0%24; x['weekday']=((r.h0//24)+3)%7; x['same_bar']=((t.h0//4)==(r.h0//4)).sum(); x['weekend']=float(x['weekday']>=5)
        # path in R (relative price risk unknown -> use pct/entry risk from trade R): close-based pct
        for k in (1,2,4,8,12,24,48): x[f'P{k}']=dirn*(c[min(h+k-1,N-1)]/e-1)*100
        n=min(r.h1-r.h0,N-h); x['MFE']=np.nanmax(dirn*((HI if dirn>0 else LO)[i,h:h+n]/e-1)*100); x['MAE']=np.nanmin(dirn*((LO if dirn>0 else HI)[i,h:h+n]/e-1)*100); x['hold']=r.h1-r.h0
        x['R']=r.R; x['h0']=r.h0; x['sym']=r.sym; x['why']=r.why; rows.append(x)
    return pd.DataFrame(rows)
if __name__=='__main__':
    for f,e in (('t_real','S1'),('t_real','C4'),('t_ws1','S1'),('t_wc4','C4')):
        t=pd.read_csv(W+f+'.csv'); t=t[t.eng==e].reset_index(drop=True); X=feats(t,e); X.to_pickle(W+f'X_{f}_{e}.pkl'); print(f,e,X.shape,X.isna().mean()[lambda z:z>.02].round(2).to_dict())
