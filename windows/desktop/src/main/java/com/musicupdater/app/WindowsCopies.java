package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.function.*;

final class WindowsCopies {
    // A middle block avoids identical leading artwork and tags. Its checksum
    // only rejects mismatches. Equal samples still require the full hash.
    private static List<Stamp> shortlist(List<Stamp> bucket,BooleanSupplier stop) {
        if(bucket.get(0).attrs.size()<512*1024)return bucket;
        Map<Long,List<Stamp>> bySample=new LinkedHashMap<>();
        var block=java.nio.ByteBuffer.allocate(16384);
        var checksum=new java.util.zip.CRC32();
        for(Stamp s:bucket){
            if(stop.getAsBoolean())return List.of();
            try(var channel=Files.newByteChannel(s.path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
                channel.position(s.attrs.size()/2);
                block.clear();
                while(block.hasRemaining()){
                    if(channel.read(block)<=0)return bucket;
                    if(stop.getAsBoolean())return List.of();
                }
                checksum.reset();
                checksum.update(block.array());
                bySample.computeIfAbsent(checksum.getValue(),ignored->new ArrayList<>()).add(s);
            }catch(IOException|SecurityException|UnsupportedOperationException unavailable){
                return bucket;
            }
        }
        List<Stamp> selected=new ArrayList<>();
        for(var matches:bySample.values())if(matches.size()>1)selected.addAll(matches);
        return selected;
    }
    record Stamp(Path path, BasicFileAttributes attrs) {
        static Stamp read(Path path) throws IOException {
            var attrs=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if(!attrs.isRegularFile() || attrs.size()==0 || !WindowsFolderScan.audioName(path))
                throw new IOException();
            return new Stamp(path,attrs);
        }
        boolean current() throws IOException {
            var now=read(path).attrs;
            return attrs.size()==now.size() && attrs.lastModifiedTime().equals(now.lastModifiedTime())
                    && Objects.equals(attrs.fileKey(),now.fileKey());
        }
    }
    record Pair(Stamp copy,Stamp keep) {
        boolean recycle(Predicate<File> trash,BooleanSupplier cancelled) throws IOException {
            if(cancelled.getAsBoolean() || !copy.current() || !keep.current()
                    || Files.isSameFile(copy.path,keep.path) || !sameContents(copy.path,keep.path,cancelled)
                    || !copy.current() || !keep.current() || cancelled.getAsBoolean())return false;
            return trash.test(copy.path.toFile());
        }
    }
    // Check cancellation during large compares as well as between files.
    static boolean sameContents(Path left,Path right,BooleanSupplier stop)throws IOException{
        if(stop.getAsBoolean())throw new InterruptedIOException();
        try(InputStream a=Files.newInputStream(left,LinkOption.NOFOLLOW_LINKS);
            InputStream b=Files.newInputStream(right,LinkOption.NOFOLLOW_LINKS)){
            byte[] x=new byte[65536],y=new byte[x.length];
            while(true){
                if(stop.getAsBoolean())throw new InterruptedIOException();
                int n=a.readNBytes(x,0,x.length);
                int m=b.readNBytes(y,0,y.length);
                if(n!=m||!Arrays.equals(x,0,n,y,0,m))return false;
                if(n<x.length)return true;
            }
        }
    }
    static Map<String,Pair> find(List<String> files,BooleanSupplier cancelled) {
        List<Stamp> fresh=new ArrayList<>(files.size());
        for(String file:files){
            if(cancelled.getAsBoolean())return Map.of();
            try{fresh.add(Stamp.read(Path.of(file)));}
            catch(IOException|SecurityException ignored){}
        }
        return findScanned(fresh,cancelled);
    }
    // The directory walker already knows all file sizes. Recheck the actual
    // candidates after hashing and again before any user-confirmed removal.
    static Map<String,Pair> findScanned(List<Stamp> scanned,BooleanSupplier cancelled) {
        Map<Long,List<Stamp>> sizes=new HashMap<>();
        Map<String,Pair> result=new HashMap<>();
        for(Stamp s:scanned){
            if(cancelled.getAsBoolean())return Map.of();
            sizes.computeIfAbsent(s.attrs.size(),k->new ArrayList<>()).add(s);
        }
        byte[] buffer=new byte[131072];
        for(var candidates:sizes.values()){
            if(candidates.size()<2)continue;
            Map<String,Stamp> originals=new HashMap<>();
            for(var s:shortlist(candidates,cancelled)){
                if(cancelled.getAsBoolean())return Map.of();
                try(var in=Files.newInputStream(s.path,LinkOption.NOFOLLOW_LINKS)){
                    var hash=MessageDigest.getInstance("SHA-256");
                    for(int n;(n=in.read(buffer))!=-1;){
                        if(cancelled.getAsBoolean())return Map.of();
                        hash.update(buffer,0,n);
                    }
                    if(!s.current())continue;
                    var keep=originals.putIfAbsent(HexFormat.of().formatHex(hash.digest()),s);
                    if(keep!=null && keep.current() && !Files.isSameFile(s.path,keep.path))
                        result.put(s.path.toString(),new Pair(s,keep));
                }catch(IOException|SecurityException|UnsupportedOperationException ignored){}
                catch(NoSuchAlgorithmException ex){throw new AssertionError(ex);}
            }
        }
        return Map.copyOf(result);
    }
}
