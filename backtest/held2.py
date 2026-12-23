import pandas as pd,numpy as np
W='/home/claude/work/'; exec(open(W+'sig.py').read().split('for f,e,cap,tests')[0])
X=pd.read_pickle(W+'X_t_f2_C4.pkl'); R=pd.read_pickle(W+'X_t_real_C4.pkl')
key=set(zip(R.sym,R.h0)); C=X[X.bat==2]; own=[(s,h) in key for s,h in zip(C.sym,C.h0)]
sets={'traded':R,'phase C4, not traded':C[~np.array(own)],'other phases':X[X.bat!=2],'other 21-24':X[(X.bat!=2)&(X.h0<482136)],'other 25-26':X[(X.bat!=2)&(X.h0>=482136)],'spot phase':X[X.bat==3],'S1 phase':X[X.bat==1],'storm':X[X.bat==0]}
for n,f in {'ret24<20':lambda Z:Z.ret24h<20,'ret24<15':lambda Z:Z.ret24h<15,'ret24<10':lambda Z:Z.ret24h<10,'atr1h<2%':lambda Z:Z.atr1h_pct<2,'above50<=60':lambda Z:Z.alts_above50d<=60}.items():
    for k,Z in sets.items():
        m=f(Z)
        if (~m).sum()<5: continue
        a,b,na,nb,p=T(Z,m,10,4000); w1=(Z.R[m]>0).mean()*100; w2=(Z.R[~m]>0).mean()*100; print(f'{n:12} {k:22} keep {na:3} {a:+.2f} win{w1:3.0f}% | drop {nb:3} {b:+.2f} win{w2:3.0f}% raw {Z.R[~m].mean():+.2f} | p={p:.3f}')
