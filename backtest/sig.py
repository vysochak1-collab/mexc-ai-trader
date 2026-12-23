import pandas as pd,numpy as np
W='/home/claude/work/'; rng=np.random.default_rng(3)
def T(X,m,cap,n=20000):
    X=X.copy(); X['Rc']=X.R.clip(upper=cap); X['k']=X.h0//24; X['m']=m.values
    g=X.groupby('k').agg(s=('Rc','sum'),n=('Rc','size'),m=('m','mean')); s=g.s.values;c=g.n.values;mm=g.m.values
    d=lambda q:(s*q).sum()/(c*q).sum()-(s*(1-q)).sum()/(c*(1-q)).sum()
    o=d(mm); P=np.array([d(rng.permutation(mm)) for _ in range(n)]); return X.Rc[m.values].mean(),X.Rc[~m.values].mean(),m.sum(),(~m).sum(),(P>=o).mean()
for f,e,cap,tests in (('t_real','S1',99,{'low<=15':lambda X:X.alts_new_low24<=15,'low<=10':lambda X:X.alts_new_low24<=10,'alt24>-3.5':lambda X:X.alts_ret24_med>-3.5,'not 0/20h':lambda X:~X.h0.floordiv(4).mul(4).mod(24).isin([0,20])}),('t_ws1','S1',99,None),('t_real','C4',10,{'above50<=60':lambda X:X.alts_above50d<=60,'btc1h>0.5':lambda X:X.btc_1h_dist50>.5}),('t_wc4','C4',10,None)):
    X=pd.read_pickle(W+f'X_{f}_{e}.pkl'); tests=tests or last; last=tests
    for n,fn in tests.items():
        for nm,q in (('all',X),('21-24',X[X.h0<482136]),('25-26',X[X.h0>=482136])):
            a,b,na,nb,p=T(q,fn(q),cap,4000); print(f'{f:7}{e} {n:12} {nm:6} keep {na:3} avg {a:+.2f} | drop {nb:3} avg {b:+.2f} | p={p:.4f}')
