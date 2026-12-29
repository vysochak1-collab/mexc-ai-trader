/* Акції на MEXC: перевірка правил вкладки «Акції» на денній історії бірж США.
   Дані: d.bin = int n, N; int day[n] (порядковий номер дня); char name[N][16]; int flag[N] (1 – є на MEXC, 2 – акція, не фонд);
   float O,H,L,C,V [N][n]; unsigned char sp[N][n] (1 – була в S&P 500 того дня).
   rep.bin (поруч із d.bin): unsigned char rep[N][n], 1 – сесія, що першою торгує квартальний звіт акції.
   Збірка: gcc -O3 -o stocks stocks.c -lm      Запуск: ./stocks d.bin uni=1 seed=1 [параметр=значення]
   Без параметрів працюють правила v28.19; v28.18 – це rep=0 mshare=1 fshare=1. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
static int n,N,*cal,*flag;static char(*nm)[16];static float*D[5];static unsigned char*SM;
#define AT(f,j,i) D[f][(size_t)(j)*n+(i)]
static double uni=1,trend=.05,atrmin=.025,rsimax=15,lvl=1,gap=1,take=.75,stop=4,maxd=10,armed=20,slots=8,perday=4,size=.15,cap=.03,weak=.5,sprsi=50,liq=2e7,pmin=5,cost=.0007,slip=.001,fund=0,shorts=1,longs=1,seed=1,from=20050101,to=20991231,trades=0,daily=0,cset=0,sscore=1,rep=1,many=20,few=6,mshare=4./3,fshare=2./3,be=0,tr=0,opt=0;static unsigned char*RP;
static struct{const char*k;double*v;}PR[]={{"uni",&uni},{"trend",&trend},{"atrmin",&atrmin},{"rsimax",&rsimax},{"lvl",&lvl},{"gap",&gap},{"take",&take},{"stop",&stop},{"maxd",&maxd},{"armed",&armed},{"slots",&slots},{"perday",&perday},{"size",&size},{"cap",&cap},{"weak",&weak},{"sprsi",&sprsi},{"liq",&liq},{"pmin",&pmin},{"cost",&cost},{"slip",&slip},{"fund",&fund},{"shorts",&shorts},{"longs",&longs},{"seed",&seed},{"from",&from},{"to",&to},{"trades",&trades},{"daily",&daily},{"cset",&cset},{"sscore",&sscore},{"rep",&rep},{"many",&many},{"few",&few},{"be",&be},{"tr",&tr},{"opt",&opt},{"mshare",&mshare},{"fshare",&fshare}};
static void*xm(size_t b){void*p=calloc(1,b);if(!p){puts("no memory");exit(1);}return p;}
static unsigned long long rng;static double rnd(void){rng^=rng<<13;rng^=rng>>7;rng^=rng<<17;return(rng>>11)*(1.0/9007199254740992.0);}
static int ymd(int o){int z=o+305,era=z/146097;unsigned doe=z-era*146097,yoe=(doe-doe/1460+doe/36524-doe/146096)/365;int y=yoe+era*400;unsigned doy=doe-(365*yoe+yoe/4-yoe/100),mp=(5*doy+2)/153,d=doy-(153*mp+2)/5+1,m=mp<10?mp+3:mp-9;return(y+(m<=2))*10000+m*100+d;}
typedef struct{int j,side,d0,days;double e,q,st,tp,atrp,sz;}Pos;typedef struct{int j;double score;}Cd;
static int cmp(const void*a,const void*b){double x=((Cd*)a)->score,y=((Cd*)b)->score;return x<y?1:x>y?-1:0;}
/* увечері, лише для досліджень (у програмі SL стоїть на місці): be – SL у нуль після be ATR прибутку, tr – SL слідом за закриттям на відстані tr ATR,
   opt=1 – коли за день зачеплено і SL, і TP, першим вважати TP */
static void move(Pos*p,double cl){double s=p->side,at=p->atrp*p->e;if(be>0&&s*(cl-p->e)>=be*at&&s*(p->e-p->st)>0)p->st=p->e;if(tr>0&&s*(cl-s*tr*at-p->st)>0)p->st=cl-s*tr*at;}
int main(int c,char**v){if(c<2){puts("d.bin?");return 1;}for(int i=2;i<c;i++){char*e=strchr(v[i],'=');int ok=0;if(e){*e=0;for(size_t k=0;k<sizeof PR/sizeof*PR;k++)if(!strcmp(PR[k].k,v[i])){*PR[k].v=atof(e+1);ok=1;}}if(!ok){printf("unknown parameter %s\n",v[i]);return 1;}}
 FILE*f=fopen(v[1],"rb");int h[2];if(!f||fread(h,4,2,f)!=2)return 1;n=h[0];N=h[1];cal=xm(4*n);nm=xm(16*N);flag=xm(4*N);size_t nN=(size_t)n*N;if(fread(cal,4,n,f)!=(size_t)n||fread(nm,16,N,f)!=(size_t)N||fread(flag,4,N,f)!=(size_t)N)return 1;for(int k=0;k<5;k++){D[k]=xm(4*nN);if(fread(D[k],4,nN,f)!=nN)return 1;}SM=xm(nN);if(fread(SM,1,nN,f)!=nN)return 1;fclose(f);
 RP=xm(nN);if(rep>0){char q[600];strncpy(q,v[1],500);q[500]=0;char*sl=strrchr(q,'/');strcpy(sl?sl+1:q,"rep.bin");f=fopen(q,"rb");if(!f||fread(RP,1,nN,f)!=nN){printf("no %s: start with rep=0\n",q);return 1;}fclose(f);}
 float*A=xm(4*nN),*S=xm(4*nN),*S5=xm(4*nN),*R=xm(4*nN),*DV=xm(4*nN);double nan_=nan("");int SPY=0;
 for(int j=0;j<N;j++){if(!strcmp(nm[j],"SPY"))SPY=j;double a=0,s=0,s5=0,dv=0,u=0,d=0;int m=0;float pc=0;for(int i=0;i<n;i++){size_t b=(size_t)j*n+i;float cl=AT(3,j,i);A[b]=S[b]=S5[b]=R[b]=nan_;DV[b]=0;if(isnan(cl)){m=0;s=s5=dv=0;continue;}
   double H=AT(1,j,i),L=AT(2,j,i),tr=H-L;if(m){if(fabs(H-pc)>tr)tr=fabs(H-pc);if(fabs(L-pc)>tr)tr=fabs(L-pc);}a=m?a+(tr-a)/14:tr;if(m){double x=cl-pc,up=x>0?x:0,dn=x<0?-x:0;if(m==1){u=up;d=dn;}else{u+=(up-u)/2;d+=(dn-d)/2;}}
   double q=isnan(AT(4,j,i))?0:(double)cl*AT(4,j,i);s+=cl;s5+=cl;dv+=q;m++;if(m>200)s-=AT(3,j,i-200);if(m>5)s5-=AT(3,j,i-5);if(m>20){double z=isnan(AT(4,j,i-20))?0:(double)AT(3,j,i-20)*AT(4,j,i-20);dv-=z;}
   if(m>=14)A[b]=a;if(m>=200)S[b]=s/200;if(m>=5)S5[b]=s5/5;if(m>=20)DV[b]=dv/20;if(m>=7)R[b]=100*u/(u+d+1e-12);pc=cl;}}
 rng=88172645463325252ULL+(unsigned long long)(seed*7919);double eq=1000,pk=1000,mdd=0,pe=1000,yeq=1000,s1=0,s2=0,expo=0;int yy=0,nd=0,nt[2]={0,0},nw[2]={0,0};double sr[2]={0,0},sg[2]={0,0},sl[2]={0,0},sd[2]={0,0};static Pos P[8192];int np=0;char ys[900]="";double cash=1000;FILE*ft=trades>0?fopen("trades.csv","w"):0,*fd=daily>0?fopen("equity.csv","w"):0;if(ft)fprintf(ft,"sym,side,opened,closed,entry,exit,pnl_pct,size_pct,why,days\n");Cd*K=xm(sizeof(Cd)*N);
 unsigned char*use=xm(N);for(int j=0;j<N;j++){unsigned long long u=j*2654435761ULL+(unsigned long long)cset*0x9E3779B97F4A7C15ULL;u^=u>>29;u*=0xbf58476d1ce4e5b9ULL;u^=u>>32;use[j]=cset>0?(u%10000)<5000:1;}
 for(int i=210;i<n-1;i++){int d=i+1,Y=ymd(cal[d]);if(Y<from||Y>to)continue;if(yy&&Y/10000!=yy){char b[60];snprintf(b,60," %d:%+.1f%%",yy,(eq/yeq-1)*100);strcat(ys,b);yeq=eq;}yy=Y/10000;double eq0=eq;int open0[2]={0,0};for(int k=0;k<np;k++)open0[P[k].side<0]++;int held=np;
  /* 1. відкриті угоди: стоп, тейк, вечірнє закриття */
  static unsigned char busy[4096];memset(busy,0,N<4096?N:4096);for(int k=0;k<np;k++)busy[P[k].j]=1;
  for(int k=0;k<np;k++){Pos*p=P+k;int j=p->j;double s=p->side,o=AT(0,j,d),H=AT(1,j,d),L=AT(2,j,d),cl=AT(3,j,d);p->days++;if(isnan(cl)){int later=0;for(int z=d+1;z<n&&z<d+15;z++)if(!isnan(AT(3,j,z)))later=1;if(later)continue;double x=nan_;for(int z=d-1;isnan(x)&&z>0;z--)x=AT(3,j,z);o=H=L=cl=x;}
   double x=0;int why=0;if(s*(o-p->st)<=0){x=o;why=1;}else if(opt>0&&s*((s>0?H:L)-p->tp)>=0){x=s*(o-p->tp)>=0?o:p->tp;why=2;}else if(s*((s>0?L:H)-p->st)<=0){x=p->st;why=1;}else if(s*(o-p->tp)>=0){x=o;why=2;}else if(s*((s>0?H:L)-p->tp)>=0){x=p->tp;why=2;}else{double a=S5[(size_t)j*n+d],ph=s>0?AT(1,j,i):AT(2,j,i);if((!isnan(a)&&s*(cl-a)>0)||s*(cl-ph)>0){x=cl;why=3;}else if(p->days>=maxd){x=cl;why=4;}}
   if(why){double r=s*(x/p->e-1)-(cost+(why==1?slip:0))*x/p->e-fund*p->days;cash+=p->q*p->e*r;int w=s<0;nt[w]++;sr[w]+=r;sd[w]+=p->days;if(r>0){nw[w]++;sg[w]+=r;}else sl[w]-=r;if(ft)fprintf(ft,"%s,%d,%d,%d,%.4f,%.4f,%.3f,%.2f,%d,%d\n",nm[j],p->side,ymd(cal[p->d0]),Y,p->e,x,r*100,p->sz*100,why,p->days);P[k]=P[--np];k--;}else move(p,cl);}
  /* 2. рівні на сьогодні за даними вчорашнього вечора */
  double sp=AT(3,SPY,i),s200=S[(size_t)SPY*n+i],spr=R[(size_t)SPY*n+i];int bear=!(sp>s200);
  for(int w=0;w<2;w++){int s=w?-1:1;if(w?(shorts<=0||!bear||!(spr>=sprsi)):longs<=0)continue;int m=0;
   for(int j=0;j<N;j++){size_t b=(size_t)j*n+i;int u=(int)uni;if(!use[j]||busy[j]||(!((u&1)&&SM[b])&&!((u&2)&&(flag[j]&1)))||((u&4)&&!(flag[j]&2)))continue;double cl=AT(3,j,i),a=A[b];if(isnan(cl)||isnan(S[b])||isnan(a)||cl<pmin||DV[b]<liq||a/cl<atrmin)continue;double dist=s*(cl/S[b]-1),r=s>0?R[b]:100-R[b];if(dist<trend||!(r<=rsimax))continue;
    double ext=cl;for(int z=1;z<=5;z++){double x=AT(3,j,i-z);if(s*(x-ext)>0)ext=x;}double mv=s*(ext-cl)/a;K[m].j=j;K[m++].score=(w&&sscore<=0)?a/cl:fmin(a/cl/.04,2)+fmin(mv/2,2)+fmin(dist/.2,3);}
   double day=m>=(int)many?mshare:m<=(int)few?fshare:1; /* скільки акцій пройшли відбір: сильний чи слабкий день */
   qsort(K,m,sizeof(Cd),cmp);if(m>(int)armed)m=(int)armed;for(int a=m-1;a>0;a--){int b=(int)(rnd()*(a+1));Cd t=K[a];K[a]=K[b];K[b]=t;}
   int nn=0;for(int z=0;z<m&&open0[w]+nn<(int)slots&&nn<(int)perday;z++){int j=K[z].j;double pc=AT(3,j,i),at=A[(size_t)j*n+i],lv=pc-s*lvl*at,o=AT(0,j,d),H=AT(1,j,d),L=AT(2,j,d),cl=AT(3,j,d);if(isnan(cl))continue;if(RP[(size_t)j*n+d]||(d+1<n&&RP[(size_t)j*n+d+1]))continue; /* звіт */ if(s*(lv-o)>gap*at)continue;double e;if(s*(o-lv)<=0)e=o;else if(s*((s>0?L:H)-lv)<=0)e=lv;else continue;
     double sz=fmin(size,cap/(stop*at/e))*(bear?weak:1)*day;Pos p={.j=j,.side=s,.d0=d,.days=0,.e=e*(1+s*cost),.st=e-s*stop*at,.tp=e+s*take*at,.atrp=at/e};p.q=sz*eq0/p.e;p.sz=sz;nn++;
     if(s*((s>0?L:H)-p.st)<=0){double r=s*(p.st/p.e-1)-(cost+slip)*p.st/p.e;cash+=p.q*p.e*r;nt[w]++;sr[w]+=r;sl[w]-=r;if(ft)fprintf(ft,"%s,%d,%d,%d,%.4f,%.4f,%.3f,%.2f,1,0\n",nm[j],s,Y,Y,p.e,p.st,r*100,sz*100);continue;}
     move(&p,cl);if(np<8192)P[np++]=p;}}
  double u=0,g=0;for(int k=0;k<np;k++){double cl=AT(3,P[k].j,d);for(int z=d;isnan(cl)&&z>0;z--)cl=AT(3,P[k].j,z);u+=P[k].q*P[k].side*(cl-P[k].e);g+=P[k].q*cl;}(void)held;eq=cash+u;if(eq>pk)pk=eq;if(1-eq/pk>mdd)mdd=1-eq/pk;double r=eq/pe-1;pe=eq;s1+=r;s2+=r*r;nd++;expo+=g/eq;if(fd)fprintf(fd,"%d,%.4f,%d,%.3f\n",Y,eq,np,g/eq);}
 {char b[60];snprintf(b,60," %d:%+.1f%%",yy,(eq/yeq-1)*100);strcat(ys,b);}double yrs=nd/252.0;
 printf("final=%.0f cagr=%.2f dd=%.2f sharpe=%.2f exposure=%.2f | long n=%d wr=%.1f avg=%.3f pf=%.2f days=%.1f | short n=%d wr=%.1f avg=%.3f pf=%.2f days=%.1f |%s\n",eq,(pow(eq/1000,1/yrs)-1)*100,mdd*100,s1/nd/sqrt(s2/nd-s1/nd*s1/nd)*sqrt(252),expo/nd,nt[0],nt[0]?100.0*nw[0]/nt[0]:0,nt[0]?sr[0]/nt[0]*100:0,sg[0]/(sl[0]+1e-9),nt[0]?sd[0]/nt[0]:0,nt[1],nt[1]?100.0*nw[1]/nt[1]:0,nt[1]?sr[1]/nt[1]*100:0,sg[1]/(sl[1]+1e-9),nt[1]?sd[1]/nt[1]:0,ys);
 return 0;}
