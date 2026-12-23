import pandas as pd
def L(f): return pd.read_csv(f,header=None,names=['e','s','h','sl'],keep_default_na=False)
for a,b in (('dump1.csv','k1.csv'),('dump2.csv','k2.csv')):
    x=L('/home/claude/work/'+a); x=x[x.e==('S1' if '1' in a else 'C4')]; y=L('/home/claude/work/'+b); m=x.merge(y,on=['s','h'],how='outer',indicator=True); print(a,len(x),len(y),m._merge.value_counts().to_dict(),'max sl diff',(m.sl_x/m.sl_y-1).abs().max()); print(m[m._merge!='both'].head(8).to_string())
x=[l.split(',') for l in open('/home/claude/work/dumpb.csv') if l[0]!='S' and l[0]!='C']; x=pd.DataFrame(x).iloc[:,:6]; x.columns=['h','b','d','v','n','a']; x['a']=x.a.astype(float); y=pd.read_csv('/home/claude/work/kb.csv',header=None,names=['h','b','d','v','n','a']); x=x.astype({'h':int,'b':int,'d':float,'v':float,'n':int}); y['b']=y.b.map({'USDT_SHIELD':0,'S1_SHORT':1,'TURTLE_C4':2,'SPOT_CC':3}); m=x.merge(y,on='h'); print(len(m),'baton agree',(m.b_x==m.b_y).mean(),'dist',(m.d_x-m.d_y).abs().max(),'vol',(m.v_x-m.v_y).abs().max(),'nq agree',(m.n_x==m.n_y).mean())

print('breadth max diff',(m.a_x-m.a_y).abs().max(),'agree >60:',((m.a_x>60)==(m.a_y>60)).mean())
