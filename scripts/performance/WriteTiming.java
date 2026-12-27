/** Run with java scripts/performance/WriteTiming.java. Reports host-only 16 MiB write medians in ms. */
import java.util.*;
import java.io.*;
public class WriteTiming{
 public static void main(String[] args)throws Exception{
  File f=File.createTempFile("timing-",".part");byte[] bytes=new byte[65536];new Random(30).nextBytes(bytes);
  try{
   System.out.println("Chunk bytes | direct ms | buffered ms");
   for(int n:new int[]{1024,8192,16384,65536}){
    long[][] times=new long[2][11];
    for(int round=-3;round<11;round++)for(int pass=0;pass<2;pass++){
      int mode=(round+pass)&1;
      long start=System.nanoTime();
      try(FileOutputStream raw=new FileOutputStream(f);OutputStream out=mode==0?raw:new BufferedOutputStream(raw,65536)){
       for(int k=0;k<16777216;k+=n)out.write(bytes,0,n);
       out.flush();raw.getFD().sync();
      }
      if(f.length()!=16777216)throw new AssertionError();
      if(round>=0)times[mode][round]=System.nanoTime()-start;
    }
    for(long[] row:times)Arrays.sort(row);
    System.out.printf("%d %.2f %.2f%n",n,times[0][5]/1e6,times[1][5]/1e6);
   }
  }finally{f.delete();}
 }
}
