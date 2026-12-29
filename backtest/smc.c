/* «Ордерфлоу + BOS» (smart money) з реклами, перекладений на точні правила:
   1) старший таймфрейм робить вищі максимуми і вищі мінімуми: L1 < L2, H1 < H2 (фрактальні точки по kh свічок з боків);
   2) ціна повертається і знімає ліквідність під останнім мінімумом L2 (zone=0) або заходить у нижню частину руху L2..H2 (zone>0);
   3) на молодшому таймфреймі свічка закривається вище останнього нижчого максимуму: злам структури (BOS), вхід (entry=1 одразу, 2 на поверненні до рівня, 3 на половині руху);
   4) стоп за мінімумом, ціль H2 (tp=0) або tp ризиків, не менша за minrr ризиків. Шорт дзеркальний.
   Вхідний файл: int S; для кожного активу char name[24]; int n; double t[n]; float o[n],h[n],l[n],c[n] (свічки молодшого таймфрейму).
   Збірка: gcc -O3 -march=native -o smc smc.c -lm      Запуск усіх 324 варіантів: smc_grid.py */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
typedef struct{char nm[24];int n;double*t;float*o,*h,*l,*c;}Sym;static Sym*Y;static int S;
static double htf=14400,ltf=3600,off=0,kh=2,kl=2,zone=0,inv=1,lh=1,entry=1,wait=24,buf=.1,tp=0,minrr=1,maxhold=1000,cost=.0004,side=0,rnd=0,ideal=0,seed=1,from=0,to=9e9,dump=0,maxrisk=.2,minrisk=.0005,sweepmax=0,first=0,smin=0;
static struct{const char*k;double*v;}PR[]={{"htf",&htf},{"ltf",&ltf},{"off",&off},{"kh",&kh},{"kl",&kl},{"zone",&zone},{"inv",&inv},{"lh",&lh},{"entry",&entry},{"wait",&wait},{"buf",&buf},{"tp",&tp},{"minrr",&minrr},{"maxhold",&maxhold},{"cost",&cost},{"side",&side},{"rnd",&rnd},{"seed",&seed},{"from",&from},{"to",&to},{"dump",&dump},{"maxrisk",&maxrisk},{"minrisk",&minrisk},{"smin",&smin}};
static unsigned long long rng=88172645463325252ULL;static double rr(void){rng^=rng<<13;rng^=rng>>7;rng^=rng<<17;return(rng>>11)*(1.0/9007199254740992.0);}
typedef struct{int hi;double p;int i;}Sw;                     /* swing: high/low, price, index of the lower-timeframe bar */
typedef struct{double r,t;}Tr;static Tr*T;static int nT,cT;static void add(double r,double t){if(nT==cT){cT=cT?cT*2:65536;T=realloc(T,cT*sizeof*T);}T[nT].r=r;T[nT++].t=t;}
static void push(Sw*z,int*m,int hi,double p,int i){           /* alternating swings: of two equal types the more extreme stays */
 if(*m&&z[*m-1].hi==hi){if(hi?p>z[*m-1].p:p<z[*m-1].p){z[*m-1].p=p;z[*m-1].i=i;}return;}
 if(*m==64){memmove(z,z+32,32*sizeof*z);*m=32;}z[*m].hi=hi;z[*m].p=p;z[(*m)++].i=i;}
static int limfill=0;static double walk(Sym*s,int i,int d,double e,double sl,double t,int*end){ /* from bar i on; the stop goes first */
 double q=fabs(e-sl);for(int k=i;k<s->n;k++){double lo=d>0?s->l[k]:s->h[k],hi=d>0?s->h[k]:s->l[k];double x=0;int ok=0;
  if(d*(s->o[k]-sl)<=0&&k>i){x=s->o[k];ok=1;}else if(d*(lo-sl)<=0){x=sl;ok=1;}else if(d*(hi-t)>=0&&!(limfill&&k==i)){x=t;ok=1;}else if(k-i>=maxhold||k==s->n-1){x=s->c[k];ok=1;}
  if(ok){*end=k;return d*(x-e)/q-cost*(e+x)/q;}}*end=s->n-1;return 0;}
static void go(Sym*s,int d){                                   /* d=+1 long, d=-1 short: prices are mirrored by the sign */
 int n=s->n,mH=0,mL=0;Sw zh[64],zl[64];double*bh=malloc(8*(n+8)),*bl=malloc(8*(n+8));int*bi=malloc(4*(n+8)),*bj=malloc(4*(n+8));int nb=0,open=0;double ch=0,cl=0;int ci=0,cj=0;long long B=-1;
 double atr=0;int busy=-1,used=-1,arm=0,armi=-1;double low=0;int lowi=0;double pend=0,psl=0,ptp=0;int pto=-1;
 for(int i=0;i<n-1;i++){
  double H=d>0?s->h[i]:-s->l[i],L=d>0?s->l[i]:-s->h[i],C=d*s->c[i];double trr=H-L;atr=i?atr+(trr-atr)/20:trr;
  /* a new pending limit order may be filled inside this bar */
  if(pto>=0){if(i>pto||H>=ptp){pto=-1;}else if(L<=pend){int e;double E=d*s->o[i]<pend?d*s->o[i]:pend;limfill=1;double r=walk(s,i,d,d*E,d*psl,d*ptp,&e);limfill=0;if(s->t[i]>=from&&s->t[i]<to){add(r,s->t[i]);if(dump>0)printf("T %s %d %.0f %.8g %.8g %.8g %.3f %d\n",s->nm,d,s->t[i],d*E,d*psl,d*ptp,r,e-i);}busy=e;pto=-1;}}
  /* higher timeframe */
  long long b=(long long)floor((s->t[i]+off)/htf);if(b!=B){if(B>=0&&open){bh[nb]=ch;bl[nb]=cl;bi[nb]=ci;bj[nb]=cj;nb++;}B=b;ch=H;cl=L;ci=cj=i;open=1;}else{if(H>ch){ch=H;ci=i;}if(L<cl){cl=L;cj=i;}}
  int closed=(long long)floor((s->t[i]+ltf+off)/htf)!=b||(long long)floor((s->t[i+1]+off)/htf)!=b;
  if(closed&&open){bh[nb]=ch;bl[nb]=cl;bi[nb]=ci;bj[nb]=cj;nb++;open=0;
   int k=(int)kh,q=nb-1-k;if(q>=k){int up=1,dn=1;for(int z=1;z<=k;z++){if(!(bh[q]>=bh[q-z]&&bh[q]>bh[q+z]))up=0;if(!(bl[q]<=bl[q-z]&&bl[q]<bl[q+z]))dn=0;}
    if(up&&dn){if(bi[q]<bj[q]){push(zh,&mH,1,bh[q],bi[q]);push(zh,&mH,0,bl[q],bj[q]);}else{push(zh,&mH,0,bl[q],bj[q]);push(zh,&mH,1,bh[q],bi[q]);}}else if(up)push(zh,&mH,1,bh[q],bi[q]);else if(dn)push(zh,&mH,0,bl[q],bj[q]);}}
  /* lower timeframe swings */
  {int k=(int)kl,q=i-k;if(q>=k){int up=1,dn=1;double hq=d>0?s->h[q]:-s->l[q],lq=d>0?s->l[q]:-s->h[q];for(int z=1;z<=k;z++){double a=d>0?s->h[q-z]:-s->l[q-z],e=d>0?s->h[q+z]:-s->l[q+z],f=d>0?s->l[q-z]:-s->h[q-z],g=d>0?s->l[q+z]:-s->h[q+z];if(!(hq>=a&&hq>e))up=0;if(!(lq<=f&&lq<g))dn=0;}
    if(up&&dn){}else if(up)push(zl,&mL,1,hq,q);else if(dn)push(zl,&mL,0,lq,q);}}
  if(i<=busy||pto>=0)continue;
  /* setup: L1 H1 L2 H2 (maybe followed by L3) */
  int e=mH-1;if(e>=0&&!zh[e].hi)e--;if(e<3||!zh[e].hi)continue;double H2=zh[e].p,L2=zh[e-1].p,H1=zh[e-2].p,L1=zh[e-3].p;int id=zh[e].i;
  if(id==used)continue;if(!(H2>H1&&L2>L1)){arm=0;continue;}
  if(armi!=id){armi=id;arm=0;/* the way from the high to this bar */for(int z=id+1;z<=i;z++){double hz=d>0?s->h[z]:-s->l[z],lz=d>0?s->l[z]:-s->h[z];if(hz>H2){used=id;break;}if(!arm||lz<low){low=lz;lowi=z;}arm=1;}if(used==id)continue;}
  else{if(H>H2){used=id;continue;}if(!arm||L<low){low=L;lowi=i;}arm=1;}
  double lev=L2+zone*(H2-L2),bad=inv>1?L2:L1;if(low<=bad){used=id;continue;}if(!(low<lev))continue;
  /* the lower high that led to the low, or simply the last one */
  double bos=0;int fnd=0;for(int z=mL-1;z>=0;z--)if(zl[z].hi&&zl[z].i>id&&(lh<=0||zl[z].i<lowi||zl[z].i==lowi)){bos=zl[z].p;fnd=1;break;}
  if(!fnd||!(C>bos)||lowi>=i)continue;double pc=i?d*s->c[i-1]:C;(void)pc;
  used=id;double sl=low-buf*atr,E=entry==1?d*s->o[i+1]:entry==2?bos:low+.5*(H-low);double q=E-sl;if(q<=0)continue;double rk=q/fabs(E);if(rk>maxrisk||rk<minrisk)continue;double t=tp>0?E+tp*q:H2;if((t-E)/q<minrr)continue;
  if(entry==1){int en;double r=walk(s,i+1,d,d*E,d*sl,d*t,&en);if(s->t[i+1]>=from&&s->t[i+1]<to){add(r,s->t[i+1]);if(dump>0)printf("T %s %d %.0f %.8g %.8g %.8g %.3f %d\n",s->nm,d,s->t[i+1],d*E,d*sl,d*t,r,en-i-1);
     for(int z=0;z<(int)rnd;z++){int a=(int)(rr()*(n-2));int g=0;while((s->t[a]<s->t[i]-200*86400||s->t[a]>s->t[i]+200*86400)&&g++<200)a=(int)(rr()*(n-2));double e2=s->o[a],q2=rk*e2;int en2;double r2=walk(s,a,d,e2,e2-d*q2,e2+d*q2*(t-E)/q,&en2);T[nT-1].r=T[nT-1].r;static int once=0;(void)once;extern double RN,RS,RC;RN+=r2;RS+=r2*r2;RC++;}}busy=en;}
  else{pend=E;psl=sl;ptp=t;pto=i+(int)wait;}
 }
 free(bh);free(bl);free(bi);free(bj);}
double RN=0,RS=0,RC=0;
static int cT_(const void*a,const void*b){double x=((Tr*)a)->t,y=((Tr*)b)->t;return x<y?-1:x>y;}
int main(int c,char**v){FILE*f=fopen(v[1],"rb");if(!f||fread(&S,4,1,f)!=1)return 1;Y=calloc(S,sizeof*Y);for(int j=0;j<S;j++){Sym*s=Y+j;if(fread(s->nm,1,24,f)!=24||fread(&s->n,4,1,f)!=1)return 1;s->t=malloc(8*s->n);if(fread(s->t,8,s->n,f)!=(size_t)s->n)return 1;float**p[4]={&s->o,&s->h,&s->l,&s->c};for(int k=0;k<4;k++){*p[k]=malloc(4*s->n);if(fread(*p[k],4,s->n,f)!=(size_t)s->n)return 1;}}fclose(f);
 char line[2000];while(fgets(line,2000,stdin)){char lab[64]="";for(char*w=strtok(line," \n");w;w=strtok(0," \n")){char*e=strchr(w,'=');if(!e){strncpy(lab,w,63);continue;}*e=0;int ok=0;for(size_t k=0;k<sizeof PR/sizeof*PR;k++)if(!strcmp(PR[k].k,w)){*PR[k].v=atof(e+1);ok=1;}if(!ok){printf("unknown %s\n",w);return 1;}}
  nT=0;RN=RS=RC=0;rng=88172645463325252ULL+(unsigned long long)(seed*7919);for(int j=0;j<S;j++){if(side>=0)go(Y+j,1);if(side<=0)go(Y+j,-1);}
  qsort(T,nT,sizeof*T,cT_);double s=0,s2=0,g=0,l=0,w=0;double h1=0,h2=0;int n1=0,n2=0;double day=0,ds=0,D=0,D2=0;int nd=0;double tm=nT?T[nT/2].t:0;
  for(int i=0;i<nT;i++){double r=T[i].r;s+=r;s2+=r*r;if(r>0){w++;g+=r;}else l-=r;if(T[i].t<tm){h1+=r;n1++;}else{h2+=r;n2++;}double dd=floor(T[i].t/86400);if(dd!=day&&i){D+=ds;D2+=ds*ds;nd++;ds=0;}day=dd;ds+=r;}if(nT){D+=ds;D2+=ds*ds;nd++;}
  double m=nd?D/nd:0,se=nd>1?sqrt((D2/nd-m*m)/nd):1;
  printf("%s n=%d wr=%.1f avg=%.4f pf=%.3f t=%.2f h1=%.4f h2=%.4f rnd=%.4f total=%.1f\n",lab,nT,nT?100*w/nT:0,nT?s/nT:0,g/(l+1e-9),se>0?m/se:0,n1?h1/n1:0,n2?h2/n2:0,RC?RN/RC:0,s);fflush(stdout);}
 return 0;}
