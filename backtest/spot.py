import sys; sys.argv=['x']; exec(open('/home/claude/work/feat.py').read().split("if __name__")[0])
# legs: reconstruct top3 at entry with app scoring; BTC leg & alt legs; alt leg until EMA25 break or cycle end
sp=pd.read_csv(W+'sp_real.csv'); from datetime import datetime
rows=[];legs=[]
for r in sp.itertuples():
    h=r.on-H0; e=r.off-H0; d=(r.on//24)-1-D0; de=(r.off//24)-1-D0; sg=np.sign(dc[0,:d+1]-de50[0,:d+1]); k=0
    while k<d and sg[d-k]==sg[d]: k+=1
    liq=np.where(Qs[:,h-1]>=5e6)[0]; liq=liq[liq>0]
    x=dict(on=pd.Timestamp(r.on*3600,unit='s').date(),off=pd.Timestamp(r.off*3600,unit='s').date(),ret=r.pnl/r.base*100,days=(r.off-r.on)/24,dist=(dc[0,d]/de50[0,d]-1)*100,dist14=(dc[0,d-14]/de50[0,d-14]-1)*100,e50_200=(de50[0,d]/de200[0,d]-1)*100,slope50=(de50[0,d]/de50[0,d-10]-1)*100,slope200=(de200[0,d]/de200[0,d-20]-1)*100,vol20=np.std(dret[0,d-19:d+1],ddof=1)*1910.5,since=k,btc30=(dc[0,d]/dc[0,d-30]-1)*100,btc90=(dc[0,d]/dc[0,d-90]-1)*100,hi90=(dc[0,d]/np.max(dh[0,d-90:d+1])-1)*100,ath=(dc[0,d]/np.nanmax(dh[0,:d+1])-1)*100,ab50=np.mean(dc[liq,d]>de50[liq,d])*100,fund=np.nanmedian([lastfund(syms[i],r.on) or 0 for i in liq]),btcret=(O[0,min(e,N-1)]/O[0,h]-1)*100,btcmax=(np.nanmax(HI[0,h:e])/O[0,h]-1)*100,nliq=len(liq))
    rows.append(x)
    top=sorted(liq,key=lambda i:-Qs[i,h-1])[:30]; c=[]
    for i in top:
        z=dc[i,:d+1]; 
        if d<31 or not np.isfinite(z[d-31:]).all(): continue
        if z[d]<=de50[i,d]: continue
        r14=z[d]/z[d-14]-1;r30=z[d]/z[d-30]-1
        if r14<=0 or r30<=0 or z[d]/np.nanmax(dh[i,d-29:d+1])-1<=-.15: continue
        q=np.diff(z)/z[:-1]; v20=max(q[-20:].std(ddof=1),.015);v30=max(q[-30:].std(ddof=1),.015); s=.5*r14/v20+.5*r30/v30; 
        if v20*19.105>=1.6: continue
        c.append((s,i,r14,r30,v20*1910.5))
    c.sort(reverse=True)
    for rk,(s,i,r14,r30,v) in enumerate(c[:3]):
        x0=d+1
        while x0<=de and dc[i,x0]>=de25[i,x0]: x0+=1
        ex=dc[i,min(x0,de)]; legs.append(dict(on=x['on'],sym=syms[i],rank=rk+1,score=s,r14=r14*100,r30=r30*100,vol=v,dist50=(dc[i,d]/de50[i,d]-1)*100,dist25=(dc[i,d]/de25[i,d]-1)*100,ret=(ex/dc[i,d]-1)*100,days=min(x0,de)-d,btc=(dc[0,min(x0,de)]/dc[0,d]-1)*100,volr=top.index(i)+1,hi30=(dc[i,d]/np.nanmax(dh[i,d-29:d+1])-1)*100))
A=pd.DataFrame(rows); pd.set_option('display.width',250); print(A.round(1).to_string())
g=A.assign(w=A.ret>0).drop(columns=['on','off']).groupby('w').median().T; print(g.round(1).to_string())
from scipy.stats import spearmanr
print({c:tuple(np.round(spearmanr(A[c],A.ret),2)) for c in A.columns if c not in('on','off','ret','days','btcret','btcmax')})
L=pd.DataFrame(legs); L['ex']=L.ret-L.btc; print(len(L),'win',(L.ret>0).mean(),'mean',L.ret.mean(),'median',L.ret.median(),'mean ex-BTC',L.ex.mean(),'median',L.ex.median()); print({c:tuple(np.round(spearmanr(L[c],L.ret),2)) for c in ('rank','score','r14','r30','vol','dist50','dist25','volr','hi30')}); print(L.sort_values('ret').round(1).to_string())
