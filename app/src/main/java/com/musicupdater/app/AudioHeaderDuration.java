package com.musicupdater.app;

/** Duration declared by a recognized audio header, not an estimate from
 * file length or bitrate. Unknown/truncated/unsupported headers yield zero. */
final class AudioHeaderDuration {
    private AudioHeaderDuration() {}
    static long milliseconds(byte[] b,long fileSize) {
        if(b==null||fileSize<=0)return 0;
        long result=0;
        if(at(b,0,"fLaC"))result=flac(b);
        else if(at(b,0,"RIFF")&&at(b,8,"WAVE"))result=wave(b,fileSize);
        else result=mp3(b,fileSize);
        return result>0&&result<=86400000L?result:0;
    }
    private static boolean at(byte[] b,int p,String text){
        if(p<0||p>b.length-text.length())return false;
        for(int i=0;i<text.length();i++)if((b[p+i]&255)!=text.charAt(i))return false;
        return true;
    }
    private static long be32(byte[] b,int p){
        if(p<0||p>b.length-4)return -1;
        return ((long)(b[p]&255)<<24)|((long)(b[p+1]&255)<<16)|((long)(b[p+2]&255)<<8)|(b[p+3]&255);
    }
    private static long le32(byte[] b,int p){
        if(p<0||p>b.length-4)return -1;
        return ((long)(b[p+3]&255)<<24)|((long)(b[p+2]&255)<<16)|((long)(b[p+1]&255)<<8)|(b[p]&255);
    }
    private static int le16(byte[] b,int p){
        return p>=0&&p<=b.length-2?(b[p]&255)|((b[p+1]&255)<<8):0;
    }
    private static long samples(long count,long rate){
        return count>0&&rate>0&&count<=86400L*rate?Math.round(count*1000.0/rate):0;
    }
    private static long flac(byte[] b){
        if(b.length<42||(b[4]&127)!=0||(b[5]&255)!=0||(b[6]&255)!=0||(b[7]&255)!=34)return 0;
        long packed=0;for(int p=18;p<26;p++)packed=(packed<<8)|(b[p]&255L);
        return samples(packed&0xfffffffffL,(packed>>>44)&0xfffffL);
    }
    private static long wave(byte[] b,long fileSize){
        if(b.length<12)return 0;
        long riff=le32(b,4);if(riff<4||riff+8>fileSize)return 0;
        long rate=0;int alignment=0;
        for(int p=12;p<=b.length-8;){
            long length=le32(b,p+4),end=(long)p+8+length;
            if(length<0||end>riff+8)return 0;
            if(at(b,p,"fmt ")&&length>=16&&p<=b.length-24){
                int format=le16(b,p+8);if(format!=1&&format!=3)return 0;
                rate=le32(b,p+12);alignment=le16(b,p+20);
            }else if(at(b,p,"data")){
                return alignment>0&&length%alignment==0?samples(length/alignment,rate):0;
            }
            long next=end+(length&1);if(next>Integer.MAX_VALUE||next<=p)return 0;p=(int)next;
        }
        return 0;
    }
    private static long mp3(byte[] b,long fileSize){
        int p=0;
        if(at(b,0,"ID3")){
            if(b.length<10)return 0;
            int n=0;for(int i=6;i<10;i++){int v=b[i]&255;if(v>=128)return 0;n=(n<<7)|v;}
            p=10+n+((b[3]==4&&(b[5]&16)!=0)?10:0);
        }
        if(p<0||p>b.length-4||p>=fileSize)return 0;
        long h=be32(b,p);
        if((h&0xffe00000L)!=0xffe00000L)return 0;
        int version=(int)(h>>>19)&3,layer=(int)(h>>>17)&3,rateIndex=(int)(h>>>10)&3,bitrate=(int)(h>>>12)&15;
        if(version==1||layer!=1||rateIndex==3||bitrate==0||bitrate==15)return 0;
        int rate=new int[]{44100,48000,32000}[rateIndex];
        if(version==2)rate/=2;else if(version==0)rate/=4;
        boolean mono=((h>>>6)&3)==3,crc=((h>>>16)&1)==0;
        int side=version==3?(mono?17:32):(mono?9:17);
        int x=p+4+(crc?2:0)+side;
        long frames=0;
        if(at(b,x,"Xing")||at(b,x,"Info")){
            long flags=be32(b,x+4);
            if(flags>=0&&(flags&1)!=0)frames=be32(b,x+8);
        }else if(at(b,p+36,"VBRI"))frames=be32(b,p+50);
        // A declared frame count gives encoded-frame duration; there is no
        // CBR/file-size extrapolation. Reject impossible frame counts.
        if(frames<=0||frames>fileSize/24)return 0;
        return samples(frames*(version==3?1152L:576L),rate);
    }
}
