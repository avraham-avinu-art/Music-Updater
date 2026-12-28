package com.musicupdater.app;

import java.io.*;
import java.nio.file.Path;

/** Inspect ISO BMFF box boundaries without loading media data or scanning arbitrary payloads. */
final class WindowsM4a {
    private WindowsM4a(){}
    private record Box(int kind,long end){}
    private static final int FTYP=0x66747970, MOOV=0x6d6f6f76, MDAT=0x6d646174,
            TRAK=0x7472616b, MDIA=0x6d646961, HDLR=0x68646c72, SOUN=0x736f756e, VIDE=0x76696465;
    private static Box next(RandomAccessFile f,long end)throws IOException{
        long start=f.getFilePointer();
        if(end-start<8)throw new EOFException();
        long size=Integer.toUnsignedLong(f.readInt());
        int kind=f.readInt();
        if(size==1){
            if(end-start<16)throw new EOFException();
            size=f.readLong();
        }else if(size==0)size=end-start;
        if(size<f.getFilePointer()-start||size>end-start)throw new IOException("Invalid media box");
        return new Box(kind,start+size);
    }
    private static final class Scan {
        int left=16384;
        boolean type,data,audio;
        void read(RandomAccessFile f,int parent,long end)throws IOException{
            while(f.getFilePointer()<end){
                if(--left<0)throw new IOException("Excessive media boxes");
                Box b=next(f,end);
                long remaining=b.end-f.getFilePointer();
                if(parent==0&&b.kind==FTYP&&remaining>=8)type=true;
                if(parent==0&&b.kind==MDAT&&remaining>0)data=true;
                if((parent==0&&b.kind==MOOV)||(parent==MOOV&&b.kind==TRAK)||(parent==TRAK&&b.kind==MDIA)){
                    read(f,b.kind,b.end);
                }else if(parent==MDIA&&b.kind==HDLR){
                    if(remaining<24)throw new EOFException();
                    f.skipBytes(8);
                    int handler=f.readInt();
                    if(handler==VIDE)throw new IOException("Video track");
                    if(handler==SOUN)audio=true;
                }
                f.seek(b.end);
            }
        }
    }
    static void verify(Path path)throws IOException{
        try(RandomAccessFile file=new RandomAccessFile(path.toFile(),"r")){
            Scan scan=new Scan();
            scan.read(file,0,file.length());
            if(!scan.type||!scan.data||!scan.audio)throw new IOException("Missing audio track");
        }
    }
}
