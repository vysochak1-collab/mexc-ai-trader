import subprocess,re,numpy as np
def run(f,lines):
    o=subprocess.run(['./sim',f],input='\n'.join(lines)+'\n',capture_output=True,text=True).stdout
    r=[]
    for l in o.splitlines():
        if l.startswith('   ') or not l.strip():continue
        r.append({k:(int(a),float(b),float(c),float(d),float(e)) for k,a,b,c,d,e in re.findall(r'(S1|C4) n\s*(\d+) WR\s*([\d.]+) PF\s*([\d.]+) R\s*([+-][\d.]+) avg([+-][\d.]+)',l)})
    return r
b='base start=447072 end=499656 '
for e,off,p in (('S1','c4=0 spot=0','0.0011'),('C4','s1=0','0.022')):
    base=run('real.bin',[b,'x '+off])[0][e]; a=[x[e] for x in run('real.bin',[b]+[f'r{i} {off} rnd={i} rndp={p}' for i in range(1,501)])]; A=np.array(a); print(e,base,'rnd n',A[:,0].mean().round(),'avgR',A[:,4].mean().round(3),'sd',A[:,4].std().round(3),'max',A[:,4].max(),'PF',A[:,2].mean().round(2),'share>=',(A[:,4]>=base[4]).mean())
# random on sims
for i in (1,2,3):
    for e,off,p in (('S1','c4=0 spot=0','0.004'),('C4','s1=0 spot=0','0.03')):
        A=np.array([x[e] for x in run(f'v{i}.bin',['base start=499656 end=508416']+[f'r{k} {off} rnd={k} rndp={p}' for k in range(1,101)])]); print('sim',i,e,'random avgR',A[:,4].mean().round(3))
