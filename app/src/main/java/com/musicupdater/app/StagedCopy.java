package com.musicupdater.app;

import java.io.*;
import java.util.function.BooleanSupplier;

/** Larger bounded writes reduce provider/stream calls, including SAF.
 * Never copy beyond the verified length or publish an incomplete document. */
final class StagedCopy {
    static final int BLOCK=256*1024;
    private StagedCopy(){}
    static void copy(InputStream in,OutputStream out,long expected,BooleanSupplier cancelled)
            throws IOException,InterruptedException{
        if(expected<0)throw new IOException("Invalid verified file length");
        byte[] buffer=new byte[BLOCK];long copied=0;
        while(copied<expected){
            check(cancelled);
            int n=in.read(buffer,0,(int)Math.min(buffer.length,expected-copied));
            if(n<=0)throw new EOFException("Staged file is incomplete");
            check(cancelled);
            out.write(buffer,0,n);copied+=n;
        }
        check(cancelled);
        if(in.read()!=-1)throw new IOException("Staged file grew during copy");
        out.flush();check(cancelled);
    }
    private static void check(BooleanSupplier cancelled)throws InterruptedException{
        if(Thread.currentThread().isInterrupted()||cancelled.getAsBoolean())throw new InterruptedException(AppText.download_engine_check);
    }
}
