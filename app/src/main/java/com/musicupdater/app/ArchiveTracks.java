package com.musicupdater.app;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BooleanSupplier;
import me.zhanghai.android.libarchive.Archive;
import me.zhanghai.android.libarchive.ArchiveEntry;

/** Stage verified audio in private cache. Entry paths never become filesystem paths. */
final class ArchiveTracks implements AutoCloseable {
    static final class Track {
        final String name;
        final File file;
        Track(String name, File file) { this.name=name; this.file=file; }
    }
    final List<Track> tracks=new ArrayList<>();
    private ArchiveTracks() {}

    // An archive and the source listing must never contribute to each other's track count.
    static Song trackSong(Song parent,String digest,int index,int count,String name){
        Song child=new Song();
        child.id="extracted:"+digest+":"+index;
        child.source=parent.source;
        child.title=child.sourceTitle=child.fileName=name;
        child.date=parent.date;
        child.dateEnd=parent.dateEnd;
        child.dateKind=parent.dateKind;
        if("drive".equals(parent.source)){
            child.driveSourceId=parent.driveSourceId;
            child.parentFolderId=parent.parentFolderId;
            child.parentFolderName=parent.parentFolderName;
            child.parentFolderDepth=parent.parentFolderDepth;
            child.multiTrackFolder=parent.multiTrackFolder;
        } else if(count>1 && parent.releaseTracks==count && !parent.releaseId.isEmpty()){
            child.releaseId="extracted:"+parent.releaseId+":"+digest;
            child.releaseTitle=parent.releaseTitle;
            child.releaseTracks=count;
        }
        return child;
    }

    static boolean supports(String extension){
        return ".zip".equals(extension)||".rar".equals(extension)||".7z".equals(extension);
    }

    static String leaf(String path) throws IOException {
        if(path==null || path.length()>4096 || path.startsWith("/") || path.contains("\\")
                || path.contains(":") || path.indexOf(0)>=0) throw new IOException();
        for(String part:path.split("/",-1))
            if(part.isEmpty() || part.equals(".") || part.equals(".."))throw new IOException();
        return path.substring(path.lastIndexOf('/')+1);
    }

    static long reserve(long remaining,long size) throws IOException {
        if(size<1 || size>512L*1024*1024 || size>remaining)throw new IOException();
        return remaining-size;
    }

    static ArchiveTracks stage(File source,File cache,BooleanSupplier cancelled) throws IOException {
        ArchiveTracks result=new ArchiveTracks();
        boolean complete=false;
        try {
            long reader=Archive.readNew();
            try {
                Archive.readSupportFormatZip(reader);
                Archive.readSupportFormatRar(reader);
                Archive.readSupportFormatRar5(reader);
                Archive.readSupportFormat7zip(reader);
                Archive.readOpenFileName(reader,source.getAbsolutePath().getBytes(StandardCharsets.UTF_8),65536);
                result.read(reader,cache,cancelled);
            } finally { Archive.readFree(reader); }
            complete=true;
            return result;
        } finally { if(!complete)result.close(); }
    }

    private void read(long reader,File cache,BooleanSupplier cancelled) throws IOException {
        long remaining=Math.min(2L*1024*1024*1024,(cache.getUsableSpace()-64L*1024*1024)/2);
        ByteBuffer buffer=ByteBuffer.allocateDirect(65536);
        Set<String> names=new HashSet<>();
        for(int count=0;;count++){
            if(cancelled.getAsBoolean())throw new InterruptedIOException();
            long entry=Archive.readNextHeader(reader);
            if(entry==0)break;
            if(count>=2048 || ArchiveEntry.isEncrypted(entry) || ArchiveEntry.hardlink(entry)!=null
                    || ArchiveEntry.symlink(entry)!=null)throw new IOException();
            int type=ArchiveEntry.filetype(entry);
            if(type==ArchiveEntry.AE_IFDIR)continue;
            if(type!=ArchiveEntry.AE_IFREG)throw new IOException();
            String name=leaf(ArchiveEntry.pathnameUtf8(entry));
            if(!SourceRepository.isAudio(name,"")){
                Archive.readDataSkip(reader);
                continue;
            }
            if(tracks.size()>=256 || !names.add(name.toLowerCase(Locale.ROOT)))throw new IOException();
            long bytes=ArchiveEntry.size(entry);
            remaining=reserve(remaining,bytes);
            File file=File.createTempFile("album-", ".part",cache);
            tracks.add(new Track(name,file));
            try(FileOutputStream output=new FileOutputStream(file)){
                while(true){
                    if(cancelled.getAsBoolean())throw new InterruptedIOException();
                    buffer.clear();
                    Archive.readData(reader,buffer);
                    if(buffer.position()==0)break;
                    bytes-=buffer.position();
                    if(bytes<0)throw new IOException();
                    buffer.flip();
                    while(buffer.hasRemaining())output.getChannel().write(buffer);
                }
                if(bytes!=0)throw new IOException();
            }
            AudioContent.validate(file);
        }
        if(tracks.isEmpty())throw new IOException();
    }

    @Override public void close(){
        for(Track track:tracks)track.file.delete();
    }
}
