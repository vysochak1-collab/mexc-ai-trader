import pandas as pd,numpy as np,sys
from scipy.stats import rankdata,spearmanr
W='/home/claude/work/'; SPL=482136
skip={'R','h0','sym','why','hold','MFE','MAE'}|{f'P{k}' for k in (1,2,4,8,12,24,48)}
def auc(x,y):
    r=rankdata(x); n1=y.sum(); n0=len(y)-n1
    return (r[y].sum()-n1*(n1+1)/2)/(n1*n0) if n1 and n0 else np.nan
rng=np.random.default_rng(0)
for f,e,cap in (('t_ws1','S1',99),('t_real','S1',99),('t_wc4','C4',10),('t_real','C4',10)):
    X=pd.read_pickle(W+f'X_{f}_{e}.pkl'); X['w']=X.R>0; X['Rc']=X.R.clip(upper=cap); A=X[X.h0<SPL]; B=X[X.h0>=SPL]; cl=X.h0//24
    out=[]
    for c in X.columns:
        if c in skip|{'w','Rc'}: continue
        def go(Z):
            z=Z[np.isfinite(Z[c])]; return auc(z[c].values,z.w.values), spearmanr(z[c],z.Rc)[0], z
        a1,s1,za=go(A); a2,s2,zb=go(B); at,st,zz=go(X)
        # cluster-permutation: shuffle day-cluster mean outcomes
        k=zz.h0//24; g=zz.groupby(k).agg(x=(c,'mean'),r=('Rc','mean'),n=('w','size')); s0=abs(spearmanr(g.x,g.r)[0]); rx=rankdata(g.x); rr=rankdata(g.r); rx=(rx-rx.mean())/rx.std(); rr=(rr-rr.mean())/rr.std()
        p=np.mean([abs((rx*rng.permutation(rr)).mean())>=s0 for _ in range(1000)])
        q=za[c].quantile([1/3,2/3]).values
        def tm(z): return ' '.join(f'{z.Rc[(z[c]>lo)&(z[c]<=hi)].mean():+5.2f}' for lo,hi in ((-np.inf,q[0]),(q[0],q[1]),(q[1],np.inf)))
        out.append((p,c,a1,a2,s1,s2,tm(za),tm(zb),q))
    out.sort(key=lambda z:(-float(np.sign(z[4])==np.sign(z[5]))*min(abs(z[4]),abs(z[5]))))
    print(f'\n=== {f} {e} n={len(X)} design {len(A)} check {len(B)} | mean Rc {A.Rc.mean():.2f}/{B.Rc.mean():.2f} days {cl.nunique()}')
    for p,c,a1,a2,s1,s2,ta,tb,q in out[:22]: print(f'{c:18} p{p:.3f} AUC {a1:.2f}/{a2:.2f} rho {s1:+.2f}/{s2:+.2f} | terc design {ta} | check {tb} | cuts {q[0]:.3g} {q[1]:.3g}')
    for c in ('hour','weekday'): print(c,X.groupby(['w' if False else c]).Rc.agg(['count','mean']).round(2).T.to_string())
