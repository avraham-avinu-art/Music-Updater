package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.function.*;

final class WindowsCopies {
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
                    || Files.isSameFile(copy.path,keep.path) || Files.mismatch(copy.path,keep.path)!=-1
                    || !copy.current() || !keep.current() || cancelled.getAsBoolean())return false;
            return trash.test(copy.path.toFile());
        }
    }
    static Map<String,Pair> find(List<String> files,BooleanSupplier cancelled) {
        Map<Long,List<Stamp>> sizes=new HashMap<>();
        Map<String,Pair> result=new HashMap<>();
        for(String file:files){
            if(cancelled.getAsBoolean())return Map.of();
            try{
                var s=Stamp.read(Path.of(file));
                sizes.computeIfAbsent(s.attrs.size(),k->new ArrayList<>()).add(s);
            }catch(IOException|SecurityException ignored){}
        }
        byte[] buffer=new byte[131072];
        for(var candidates:sizes.values()){
            if(candidates.size()<2)continue;
            Map<String,Stamp> originals=new HashMap<>();
            for(var s:candidates){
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
