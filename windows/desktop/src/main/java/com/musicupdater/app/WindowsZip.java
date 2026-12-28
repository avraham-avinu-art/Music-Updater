package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;

/** ZIP entries are never resolved as paths. Publish a complete directory or nothing. */
final class WindowsZip {
    static final String MIME="application/zip";
    private static final int MAX_ENTRIES=2000;
    private static final long MAX_TRACK=512L<<20, MAX_TOTAL=2L<<30;
    record Saved(List<Path> paths,long bytes){}
    private WindowsZip(){}

    static Saved download(WindowsCatalog.Track track,WindowsDestination target,WindowsMonths months,
                          long cap,boolean extract,boolean remove,BooleanSupplier stop)throws IOException{
        Path root=target.locate(WindowsDestination.SYSTEM).orElseThrow(IOException::new);
        Path temp=Files.createTempFile(root,".music-updater-",".part");
        try{
            try(OutputStream out=Files.newOutputStream(temp)){
                WindowsCatalog.transfer(track.url(),out,Math.min(1L<<30,cap),stop);
            }
            if(!target.locate(WindowsDestination.SYSTEM).filter(root::equals).isPresent())throw new IOException("Volume disconnected");
            Path folder=months.directory(root,track.date());
            return save(temp,folder,track.name(),extract,remove,
                    ()->stop.getAsBoolean()||Thread.currentThread().isInterrupted());
        }finally{
            if(target.locate(WindowsDestination.SYSTEM).filter(root::equals).isPresent())Files.deleteIfExists(temp);
        }
    }

    private static String safe(String value){
        String text=WindowsDownloads.safeName(value);
        return text.equals(".")||text.equals("..")?"_":text;
    }

    private static Path publish(Path temp,Path folder,String title,String suffix)throws IOException{
        for(int n=1;n<=10000;n++){
            Path candidate=folder.resolve(safe(title)+(n==1?"":" ("+n+")")+suffix);
            if(Files.exists(candidate,LinkOption.NOFOLLOW_LINKS))continue;
            try{return Files.move(temp,candidate);}
            catch(FileAlreadyExistsException collision){/* Another writer claimed this name. */}
        }
        throw new IOException("Name conflict");
    }

    static Saved save(Path temp,Path folder,String title,boolean extract,boolean remove,BooleanSupplier stop)throws IOException{
        long bytes=Files.size(temp);
        Path stage=extract?Files.createTempDirectory(folder,".unpacking-"):null;
        List<Path> created=new ArrayList<>(),songs=new ArrayList<>();
        boolean published=false;
        try{
            Set<String> seen=new HashSet<>();
            long total=0;
            int tracks=0;
            byte[] buffer=new byte[65536];
            try(ZipFile zip=new ZipFile(temp.toFile())){
                if(zip.size()>MAX_ENTRIES)throw new IOException("Too many entries");
                var entries=zip.entries();
                while(entries.hasMoreElements()){
                    if(stop.getAsBoolean())throw new InterruptedIOException();
                    ZipEntry entry=entries.nextElement();
                    if(entry.isDirectory())continue;
                    String path=entry.getName().replace('\\','/');
                    String leaf=path.substring(path.lastIndexOf('/')+1);
                    int dot=leaf.lastIndexOf('.');
                    String ext=dot>0?leaf.substring(dot).toLowerCase(Locale.ROOT):"";
                    if(!ext.equals(".mp3")&&!ext.equals(".m4a")){
                        if(extract&&dot>0&&WindowsFolderScan.audioName(Path.of("song"+ext)))throw new IOException("Unsupported audio");
                        continue;
                    }
                    tracks++;
                    if(!extract)continue;
                    if(entry.getSize()<=0||entry.getSize()>MAX_TRACK||entry.getSize()>MAX_TOTAL-total)
                        throw new IOException("Invalid expanded size");
                    Path part=Files.createTempFile(stage,".track-",".part");
                    created.add(part);
                    CRC32 crc=new CRC32();
                    MessageDigest hash;
                    try{hash=MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
                    long count=0;
                    try(InputStream in=zip.getInputStream(entry);OutputStream out=Files.newOutputStream(part)){
                        for(int n;(n=in.read(buffer))!=-1;){
                            if(stop.getAsBoolean())throw new InterruptedIOException();
                            if(n>entry.getSize()-count)throw new IOException("Size mismatch");
                            crc.update(buffer,0,n);hash.update(buffer,0,n);out.write(buffer,0,n);count+=n;
                        }
                    }
                    if(count!=entry.getSize()||crc.getValue()!=entry.getCrc())throw new IOException("Damaged track");
                    total+=count;
                    if(ext.equals(".mp3"))WindowsDownloads.mp3(part);else WindowsM4a.verify(part);
                    if(!seen.add(HexFormat.of().formatHex(hash.digest()))){Files.delete(part);continue;}
                    Path song=publish(part,stage,leaf.substring(0,dot),ext);
                    created.add(song);songs.add(song.getFileName());
                }
            }catch(IllegalArgumentException malformed){throw new IOException(malformed);}
            if(tracks==0)throw new IOException("No supported songs");
            if(stop.getAsBoolean())throw new InterruptedIOException();
            if(!extract)return new Saved(List.of(publish(temp,folder,title,".zip")),bytes);
            if(!remove)created.add(publish(temp,stage,title,".zip"));
            if(stop.getAsBoolean())throw new InterruptedIOException();
            Path destination=publish(stage,folder,title,"");
            published=true;
            return new Saved(songs.stream().map(destination::resolve).toList(),bytes);
        }finally{
            if(stage!=null&&!published){
                for(Path file:created)Files.deleteIfExists(file);
                Files.deleteIfExists(stage);
            }
        }
    }
}
