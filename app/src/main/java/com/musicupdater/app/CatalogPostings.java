package com.musicupdater.app;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.TreeSet;

/** Sorted positive record numbers, encoded as unsigned delta varints.
 * Small candidate buckets require no duplicate SQL rows or reverse index. */
final class CatalogPostings {
    private CatalogPostings(){}
    static void writeDelta(ByteArrayOutputStream out,int delta){
        if(delta<=0)throw new IllegalArgumentException("Non-positive posting delta");
        while(delta>=128){out.write((delta&127)|128);delta>>>=7;}
        out.write(delta);
    }
    static int[] decode(byte[] data){
        if(data==null||data.length==0)return new int[0];
        int[] out=new int[Math.min(data.length,64)];int count=0;
        long previous=0,value=0;int shift=0;
        for(byte raw:data){
            int b=raw&255;
            value|=(long)(b&127)<<shift;
            if((b&128)!=0){shift+=7;if(shift>=35)throw new IllegalArgumentException("Invalid posting varint");continue;}
            if(value<=0||previous+value>Integer.MAX_VALUE)throw new IllegalArgumentException("Invalid posting number");
            previous+=value;
            if(count==out.length)out=Arrays.copyOf(out,Math.min(data.length,Math.max(count+1,count*2)));
            out[count++]=(int)previous;value=0;shift=0;
        }
        if(shift!=0)throw new IllegalArgumentException("Truncated posting");
        return Arrays.copyOf(out,count);
    }
    static byte[] encode(Collection<Integer> numbers){
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        int previous=0;
        for(int n:new TreeSet<>(numbers)){writeDelta(out,n-previous);previous=n;}
        return out.toByteArray();
    }
    static byte[] replaceAndAppend(byte[] data,int removed,int added){
        ByteArrayOutputStream out=new ByteArrayOutputStream(data==null?8:data.length+5);
        int previous=0;
        for(int n:decode(data)){
            if(n==removed)continue;
            if(n>=added)throw new IllegalArgumentException("Posting sequence must be monotonic");
            writeDelta(out,n-previous);previous=n;
        }
        writeDelta(out,added-previous);return out.toByteArray();
    }
}
