import pandas as pd,numpy as np
exec(open('/home/claude/work/feat.py').read().split("if __name__")[0]); exec(open('/home/claude/work/sig.py').read().split('for f,e,cap,tests')[0])
B=[l.split(',') for l in open(W+'dumpb.csv') if l[0] not in 'SC']; bat={int(l[0])//24:int(l[1]) for l in B}
for f,e,own,cap,tests in (('t_f2','C4',2,10,{'above50<=60':lambda X:X.alts_above50d<=60,'btc1h>0.5':lambda X:X.btc_1h_dist50>.5}),):
    t=pd.read_csv(W+f+'.csv'); t=t[t.eng==e].reset_index(drop=True); X=feats(t,e); X['bat']=[bat.get(h//24,-1) for h in X.h0]; X.to_pickle(W+f'X_{f}_{e}.pkl'); q=X[X.bat!=own]; print(e,'outside own phase n',len(q),'avgR',q.R.clip(upper=cap).mean().round(3), q.bat.value_counts().to_dict())
    for n,fn in tests.items():
        for nm,z in [('all',q)]+[({0:'storm',1:'S1ph',2:'C4ph',3:'spot'}[bb],g) for bb,g in q.groupby('bat') if bb>=0]:
            m=fn(z); 
            if m.sum()<5 or (~m).sum()<5: continue
            aa,bb2,na,nb,p=T(z,m,cap,4000); print(f'  {n:12} {nm:5} keep {na:3} avg {aa:+.2f} | drop {nb:3} avg {bb2:+.2f} | p={p:.4f}')
    if e=='S1': print(q.groupby(q.h0//4*4%24).R.agg(['count','mean']).round(2).T)
