import com.mexcai.trader.*; import java.io.*; import java.nio.*; import java.nio.channels.*; import java.util.*;
public class Parity{
 static class Y{String n;int t0,N,m;DoubleBuffer b;double o(int k,int i){return b.get(k*N+i);} List<Candle> c1=new ArrayList<>(),c4=new ArrayList<>(),d1=new ArrayList<>();double[] tv;int[] i1;double[] ft,fr,fc;}
 static List<Candle> win(List<Candle> l,long endMs,int n){int lo=0,hi=l.size();while(lo<hi){int m=(lo+hi)/2;if(l.get(m).getTime()<endMs)lo=m+1;else hi=m;}return l.subList(Math.max(0,lo-n),lo);}
 public static void main(String[] a)throws Exception{int H0=Integer.parseInt(a[1]),H1=Integer.parseInt(a[2]);String dir=a[3];
  FileChannel f=new RandomAccessFile(a[0],"r").getChannel();MappedByteBuffer m=f.map(FileChannel.MapMode.READ_ONLY,0,f.size());m.order(ByteOrder.LITTLE_ENDIAN);int ns=m.getInt();List<Y> S=new ArrayList<>();
  for(int s=0;s<ns;s++){Y y=new Y();byte[] nm=new byte[24];m.get(nm);y.n=new String(nm).trim();y.t0=m.getInt();y.N=m.getInt();y.m=m.getInt();m.getDouble();ByteBuffer z=m.slice();z.order(ByteOrder.LITTLE_ENDIAN);z.limit(6*8*y.N);y.b=z.asDoubleBuffer();m.position(m.position()+6*8*y.N);y.ft=new double[y.m];y.fr=new double[y.m];y.fc=new double[y.m];for(int i=0;i<y.m;i++)y.ft[i]=m.getDouble();for(int i=0;i<y.m;i++)y.fr[i]=m.getDouble();for(int i=0;i<y.m;i++)y.fc[i]=m.getDouble();
   y.tv=new double[y.N];double sum=0;for(int i=0;i<y.N;i++){double q=y.o(5,i);if(!Double.isNaN(q))sum+=q;if(i>=24&&!Double.isNaN(y.o(5,i-24)))sum-=y.o(5,i-24);y.tv[i]=sum;}
   for(int st:new int[]{1,4,24}){List<Candle> L=st==1?y.c1:st==4?y.c4:y.d1;int cur=-1;double o=0,h=0,l=0,c=0,v=0;for(int i=0;i<y.N;i++){if(Double.isNaN(y.o(3,i)))continue;int k=(y.t0+i)/st;if(k!=cur){if(cur>=0)L.add(new Candle(cur*(long)st*3600000L,o,h,l,c,v));cur=k;o=y.o(0,i);h=-1e99;l=1e99;v=0;}h=Math.max(h,y.o(1,i));l=Math.min(l,y.o(2,i));c=y.o(3,i);v+=y.o(4,i);}L.add(new Candle(cur*(long)st*3600000L,o,h,l,c,v));}
   S.add(y);}
  AiBrainEngine br=new AiBrainEngine(new android.content.Context());AppSettings set=(AppSettings)null;
  // default AppSettings through synthetic ctor
  for(var ct:AppSettings.class.getDeclaredConstructors()){if(ct.getParameterCount()==0){set=(AppSettings)ct.newInstance();}}
  Y B=S.get(0);PrintWriter p1=new PrintWriter(dir+"/k1.csv"),p2=new PrintWriter(dir+"/k2.csv"),pb=new PrintWriter(dir+"/kb.csv");boolean on=false;int nq=0;
  for(int hh=H0;hh<H1;hh+=2){final int h=hh;if(h%4!=0&&h%6!=0)continue;long now=h*3600000L+6000L;long end=h*3600000L; // forming bar excluded
   int bh=h-1-B.t0;if(bh<0||bh>=B.N)continue;
   if(h%6==0||h==H0){List<Y> top=new ArrayList<>();for(int s=1;s<ns;s++){Y y=S.get(s);int i=h-1-y.t0;if(i<0||i>=y.N||AssetFilter.INSTANCE.isExcluded(y.n))continue;if(y.tv[i]>=5e6)top.add(y);}top.sort((x,w)->Double.compare(w.tv[h1(h,w)],x.tv[h1(h,x)]));List<SpotCoinCandidate> sc=new ArrayList<>();int[] kn=new int[2];
     for(int k=0;k<Math.min(30,top.size());k++){Y y=top.get(k);List<Candle> d=win(y.d1,end/86400000L*86400000L,149);if(d.isEmpty()||d.get(d.size()-1).getTime()!=end/86400000L*86400000L-86400000L)continue;double fb=0;for(int i=y.m-1;i>=0;i--)if(y.ft[i]<=h){fb=y.fr[i]*1e4*8/Math.max(1,y.fc[i]);break;}Boolean ab=br.isClosedAboveEma50_1d(d,now);if(ab!=null){kn[0]++;if(ab)kn[1]++;}SpotCoinCandidate c=br.scoreCleanCPro1d(y.n,d,fb,now);if(c!=null)sc.add(c);}
     nq=sc.size();SpotBarbellStatus st=br.computePro3AutopilotState(win(B.d1,end/86400000L*86400000L,499),0.0,on,sc,nq,new ArrayList<>(),now,new ArrayList<>(),new HashSet<>(),"",false,0,0,0,true);on=st.getSpotTriggerOn();
     if(h%24==0)pb.printf(Locale.US,"%d,%s,%.8f,%.8f,%d,%.6f%n",h,st.getActiveBaton(),st.getDistPct(),st.getBtcVol20dPct(),nq,kn[0]>0?100.0*kn[1]/kn[0]:0.0);}
   if(h%4!=0||h<Integer.parseInt(a[4]))continue;
   List<Candle> btc=win(B.c1,end,499);List<Y> top=new ArrayList<>();
   for(int s=0;s<ns;s++){Y y=S.get(s);int i=h-1-y.t0;if(i<0||i>=y.N||AssetFilter.INSTANCE.isExcludedForTrading(y.n,true))continue;if(y.tv[i]>=2e6)top.add(y);}
   top.sort((x,w)->Double.compare(w.tv[h1(h,w)],x.tv[h1(h,x)]));Map<String,Integer> rk=new HashMap<>();for(int k=0;k<Math.min(10,top.size());k++)rk.put(top.get(k).n,k+1);
   for(int e=1;e<=2;e++)for(Y y:top){if(e==1&&y.tv[h-1-y.t0]<5e6)continue;if(e==2&&!rk.containsKey(y.n))continue;int i=h-y.t0;if(i>=y.N||Double.isNaN(y.o(0,i)))continue;double lp=y.o(0,i);
     List<Candle> c1=win(y.c1,end,209),c4=win(y.c4,end,119);
     TickerSnapshot tk=new TickerSnapshot(y.n,y.n,lp,0,0,0,y.tv[i-1],0,8,now);
     SignalRecord r=br.evaluateSymbol(y.n,y.n,c1,c4,btc,tk,set,new DdBrakeStatus(0,0,1,"",false),new HashMap<>(),e==1?"S1_SHORT":"TURTLE_C4",null,0.0,rk,null,now);
     if(r!=null)(e==1?p1:p2).printf(Locale.US,"%s,%s,%d,%.10g%n",e==1?"S1":"C4",y.n,h,r.getSlPrice());}
  }p1.close();p2.close();pb.close();}
 static int h1(int h,Y y){return h-1-y.t0;}
}
