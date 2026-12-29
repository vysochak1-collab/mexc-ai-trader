import com.mexcai.trader.*;
import java.io.*;import java.nio.*;import java.nio.file.*;import java.util.*;
/** The compiled rules of the app against stocks.c on the same daily candles, trade by trade.
    v28.19: also the quarterly reports (rep.bin next to d.bin) and the size by the number of candidates in the evening. */
public class StockParity{
 static int n,N;static int[] cal;static String[] nm;static int[] flag;static float[][] D=new float[5][];static byte[] R;
 static int ymd(int o){java.time.LocalDate d=java.time.LocalDate.of(1,1,1).plusDays(o-1);return d.getYear()*10000+d.getMonthValue()*100+d.getDayOfMonth();}
 static class T{String s;int side,d0,d1,why,i;double e,x,at;boolean weak;}
 /** The next report of the stock at the evening before session d, given like Yahoo does: 8:30 of the session that trades it first. */
 static StockReport next(int j,int d,int[] Y){for(int k=d;k<Math.min(n,d+130);k++)if(R[j*n+k]!=0)return new StockReport(UsSession.INSTANCE.openMs(UsSession.INSTANCE.fromInt(Y[k]))-3600000L,false);return null;}
 public static void main(String[] a)throws Exception{
  ByteBuffer b;try(RandomAccessFile f=new RandomAccessFile(a[0],"r")){b=f.getChannel().map(java.nio.channels.FileChannel.MapMode.READ_ONLY,0,f.length()).order(ByteOrder.LITTLE_ENDIAN);}
  n=b.getInt();N=b.getInt();cal=new int[n];for(int i=0;i<n;i++)cal[i]=b.getInt();nm=new String[N];for(int j=0;j<N;j++){byte[] z=new byte[16];b.get(z);int k=0;while(k<16&&z[k]!=0)k++;nm[j]=new String(z,0,k);}
  flag=new int[N];for(int j=0;j<N;j++)flag[j]=b.getInt();for(int k=0;k<5;k++){D[k]=new float[n*N];b.asFloatBuffer().get(D[k]);b.position(b.position()+4*n*N);}
  R=new byte[n*N];byte[] z0=Files.readAllBytes(Path.of(a[0]).toRealPath().resolveSibling("rep.bin"));System.arraycopy(z0,0,R,0,R.length);int[][] cnt=new int[2][n];int[] Y=new int[n];for(int i=0;i<n;i++)Y[i]=ymd(cal[i]);int spy=Arrays.asList(nm).indexOf("SPY");
  StockEngine E=StockEngine.INSTANCE;StockFacts[] S=facts(spy,Y);List<T> out=new ArrayList<>();
  for(int j=0;j<N;j++){if((flag[j]&1)==0)continue;StockFacts[] F=facts(j,Y);T open=null;double st=0,tp=0;int days=0;
   for(int i=210;i<n-1;i++){int d=i+1;if(Y[d]<20050101)continue;boolean had=open!=null;float o=D[0][j*n+d],h=D[1][j*n+d],l=D[2][j*n+d],c=D[3][j*n+d];
    if(open!=null){days++;if(Float.isNaN(c))continue;int s=open.side;double x=0;int why=0;
     if(s*(o-st)<=0){x=o;why=1;}else if(s*((s>0?l:h)-st)<=0){x=st;why=1;}else if(s*(o-tp)>=0){x=o;why=2;}else if(s*((s>0?h:l)-tp)>=0){x=tp;why=2;}
     else{double lv=F[i]==null?0:E.exitLevel(s,F[i]);if(E.endsTonight(s,c,lv)){x=c;why=3;}else if(days>=StockEngine.MAX_SESSIONS){x=c;why=4;}}
     if(why>0){open.x=x;open.d1=Y[d];open.why=why;out.add(open);open=null;}}
    if(had||F[i]==null||S[i]==null||Float.isNaN(c)||F[i].getDate()!=Y[i])continue;StockMarket m=E.market(S[i]);
    for(int s=1;s>=-1;s-=2){if(!E.isCandidate(s,F[i],m))continue;cnt[s>0?0:1][i]++;if(open!=null||E.reportBlocks(UsSession.INSTANCE.fromInt(Y[d]),next(j,d,Y)))continue;double lv=E.level(s,F[i].getClose(),F[i].getAtr()),at=F[i].getAtr();if(E.isNewsGap(s,lv,o,at))continue;double e;
     if(s*(o-lv)<=0)e=o;else if(s*((s>0?l:h)-lv)<=0)e=lv;else continue;T t=new T();t.s=nm[j];t.side=s;t.d0=Y[d];t.e=e;t.i=i;t.at=at;t.weak=m.getWeak();st=E.stop(s,e,at);tp=E.take(s,e,at);days=0;
     if(s*((s>0?l:h)-st)<=0){t.x=st;t.d1=Y[d];t.why=1;out.add(t);}else open=t;}}}
  try(PrintWriter w=new PrintWriter(a[1])){for(T t:out)w.printf(Locale.US,"%s,%d,%d,%d,%.4f,%.4f,%.2f,%d%n",t.s,t.side,t.d0,t.d1,t.e,t.x,100*E.positionPart(.15,t.at,t.e,t.weak,E.dayShare(cnt[t.side>0?0:1][t.i])),t.why);}System.out.println(out.size()+" trades of the app rules");}
 /** Like in the app: one year of candles (251 bars) for every evening. */
 static StockFacts[] facts(int j,int[] Y){StockFacts[] r=new StockFacts[n];List<DayBar> all=new ArrayList<>();for(int i=0;i<n;i++){float c=D[3][j*n+i];if(Float.isNaN(c))  {all.clear();continue;}float v=D[4][j*n+i];all.add(new DayBar(Y[i],D[0][j*n+i],D[1][j*n+i],D[2][j*n+i],c,Float.isNaN(v)?0:v));int k=all.size();if(k>=200)r[i]=StockEngine.INSTANCE.facts(all.subList(Math.max(0,k-251),k));}return r;}
}
