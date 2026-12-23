import subprocess,re,sys
V=[l for l in open(sys.argv[1]).read().splitlines() if l.strip()]
eng=sys.argv[2]
def run(f,s,e,extra='win1d=499 win1da=149 brstrict=1'):
    o=subprocess.run(['./sim',f],input=f'base start={s} end={e} label=0 {extra}\n'+'\n'.join(V)+'\n',capture_output=True,text=True); 
    if o.stderr: print(o.stderr); 
    return [l for l in o.stdout.splitlines() if l.strip()]
A=run('real.bin',447072,482136); B=run('real.bin',482136,499656)
sims=[run(f'v{i}.bin',499656,508416) for i in (1,2,3)]
def p(l,e):
    m=re.search(e+r' n\s*(\d+) WR\s*([\d.]+) PF\s*([\d.]+) R\s*([+-][\d.]+) avg([+-][\d.]+) t\s*([-\d.]+) DD\s*([\d.]+)',l); return f'{m[1]:>4} pf{m[3]:>5} R{m[4]:>7} dd{m[7]:>5}'
def q(l): 
    m=re.search(r'SP (\S+) (\S+) \|EQ (\S+) MDD\s*([\d.]+)% Sh([-\d.]+)',l); return f'eq{float(m[3])/1000:7.2f}x dd{m[4]:>5} sh{m[5]:>5} sp{m[2]:>6}'
print(f"{'':24}| {'2021-24 design':58}| {'2025-26 check':58}| sims eq/dd")
for k,l in enumerate(A):
    n=l.split()[0]; f=(lambda z:' '.join([p(z,e) for e in eng.split(',') if e in('S1','C4')]+[q(z)]))
    print(f'{n:24}| {f(l)} | {f(B[k])} | '+' / '.join(re.search(r'EQ (\S+) MDD\s*([\d.]+)',s[k]).expand(r'\1 \2') for s in sims))
