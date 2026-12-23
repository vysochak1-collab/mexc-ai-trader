import pandas as pd,numpy as np
W='/home/claude/work/'
for f,e in (('t_real','S1'),('t_ws1','S1'),('t_real','C4'),('t_wc4','C4')):
    t=pd.read_csv(W+f+'.csv'); t=t[t.eng==e].reset_index(drop=True); X=pd.read_pickle(W+f'X_{f}_{e}.pkl'); assert len(X)==len(t) and (X.h0==t.h0).all()
    s=t.sd*100; X['mfe']=X.MFE/s; X['mae']=X.MAE/s; w=X.R>0
    print(f'\n== {f} {e}'); print(pd.DataFrame({'n':X.groupby(w).size(),'R':X.groupby(w).R.mean(),'medR':X.groupby(w).R.median(),'hold':X.groupby(w).hold.median(),'mfe':X.groupby(w).mfe.median(),'mae':X.groupby(w).mae.median(),'sl%':s.groupby(w).median()}).round(2).to_string())
    print('losers with MFE>=1R:',(X.mfe[~w]>=1).mean().round(2),'MFE>=.5R',(X.mfe[~w]>=.5).mean().round(2),'| winners MAE<-.5R',(X.mae[w]<-.5).mean().round(2))
    for k in (1,2,4,8,12,24,48):
        o=X.hold>k; p=(X[f'P{k}']/s)[o]; rem=X.R[o].clip(upper=10)-p; 
        for nm,m in (('des',X.h0[o]<482136),('chk',X.h0[o]>=482136)):
            bins=[(-9,-.5),(-.5,0),(0,.5),(.5,9)]; print(f' {k:2}h {nm} open {m.sum():3}: '+' '.join(f'[{a},{b}) n{((p>=a)&(p<b)&m).sum():3} win{(X.R[o][(p>=a)&(p<b)&m]>0).mean()*100:3.0f}% rem{rem[(p>=a)&(p<b)&m].mean():+.2f}' for a,b in bins))
