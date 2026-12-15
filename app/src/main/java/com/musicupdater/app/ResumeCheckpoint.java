package com.musicupdater.app;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.function.BooleanSupplier;

/** Private, bounded, atomically published resume checkpoints. No checkpoint
 * is a library file or a successful download. A digest verifies the prefix
 * against bytes actually received before the interruption. */
final class ResumeCheckpoint {
    private static final int MAGIC=0x4d555231;
    static final long MAX_PREFIX=256L*1024*1024;
    // The first durable prefix is small; geometric spacing bounds extra disk
    // copying during long transfers rather than rewriting the prefix each read.
    static final long FIRST_PROGRESS=256L*1024;
    private static final long MAX_CACHE=512L*1024*1024;
    private static final long MAX_AGE=7L*24*60*60*1000;
    private static final Object CACHE_LOCK=new Object();
    private final File directory,file;
    private final String key;
    ResumeCheckpoint(File directory,String identity){
        this.directory=directory;key=ResumePolicy.digestString(identity);file=new File(directory,key+".resume");
    }
    static final class Record {
        final ResumePolicy.Validator validator; final long count,created;
        Record(ResumePolicy.Validator validator,long count,long created){this.validator=validator;this.count=count;this.created=created;}
        boolean same(Record r){return count==r.count&&created==r.created&&validator.total==r.validator.total
                &&validator.tag.equals(r.validator.tag)&&validator.resource.equals(r.validator.resource);}
    }
    private Record header(DataInputStream input) throws IOException {
        if(input.readInt()!=MAGIC||!key.equals(input.readUTF()))throw new IOException("Invalid resume checkpoint");
        long created=input.readLong(),total=input.readLong(),count=input.readLong();
        ResumePolicy.Validator validator=new ResumePolicy.Validator(input.readUTF(),input.readUTF(),total);
        long now=System.currentTimeMillis();
        if(!validator.valid()||created<=0||created>now||now-created>MAX_AGE||count<=0||count>=total||count>MAX_PREFIX)
            throw new IOException("Expired or invalid resume checkpoint");
        return new Record(validator,count,created);
    }
    Record inspect(){
        if(!file.isFile())return null;
        try(DataInputStream input=new DataInputStream(new BufferedInputStream(new FileInputStream(file)))){
            Record record=header(input);
            if(file.length()<record.count+32||file.length()>record.count+2048)throw new IOException("Invalid checkpoint length");
            return record;
        }catch(IOException invalid){discard();return null;}
    }
    void restore(Record record,File staging,MessageDigest rolling,BooleanSupplier cancelled) throws IOException,InterruptedException {
        try(DataInputStream input=new DataInputStream(new BufferedInputStream(new FileInputStream(file)));
            FileOutputStream out=new FileOutputStream(staging)){
            if(!record.same(header(input)))throw new IOException("Resume checkpoint changed");
            MessageDigest verify=ResumePolicy.digest();
            byte[] buffer=new byte[65536];long left=record.count;
            while(left>0){
                if(Thread.currentThread().isInterrupted()||cancelled.getAsBoolean())throw new InterruptedException("Resume cancelled");
                int n=input.read(buffer,0,(int)Math.min(buffer.length,left));
                if(n<=0)throw new EOFException("Truncated resume checkpoint");
                out.write(buffer,0,n);verify.update(buffer,0,n);rolling.update(buffer,0,n);left-=n;
            }
            byte[] expected=new byte[32];input.readFully(expected);
            if(input.read()!=-1||!MessageDigest.isEqual(expected,verify.digest()))throw new IOException("Resume prefix checksum mismatch");
        }
        if(staging.length()!=record.count)throw new IOException("Resume staging length mismatch");
    }
    void save(File staging,ResumePolicy.Validator validator,long count,byte[] receivedDigest) throws IOException {
        if(validator==null||!validator.valid()||count<=0||count>=validator.total||count>MAX_PREFIX
                ||receivedDigest==null||receivedDigest.length!=32||staging.length()!=count)return;
        synchronized(CACHE_LOCK){
            if(!directory.isDirectory()&&!directory.mkdirs())return;
            if(directory.getUsableSpace()<count+32L*1024*1024)return;
            File temp=File.createTempFile("checkpoint-",".tmp",directory);
            try{
                try(FileOutputStream raw=new FileOutputStream(temp);
                    DataOutputStream output=new DataOutputStream(new BufferedOutputStream(raw));
                    InputStream input=new FileInputStream(staging)){
                    output.writeInt(MAGIC);output.writeUTF(key);output.writeLong(System.currentTimeMillis());
                    output.writeLong(validator.total);output.writeLong(count);output.writeUTF(validator.resource);output.writeUTF(validator.tag);
                    MessageDigest verify=ResumePolicy.digest();byte[] buffer=new byte[65536];long left=count;
                    while(left>0){int n=input.read(buffer,0,(int)Math.min(buffer.length,left));if(n<=0)throw new EOFException("Staging changed");
                        output.write(buffer,0,n);verify.update(buffer,0,n);left-=n;}
                    if(input.read()!=-1||!MessageDigest.isEqual(receivedDigest,verify.digest()))throw new IOException("Staging prefix changed");
                    output.write(receivedDigest);output.flush();raw.getFD().sync();
                }
                Files.move(temp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                pruneLocked(directory,file,false);
            }finally{temp.delete();}
        }
    }
    static boolean progressDue(long written,long previous,long total){
        if(written<=0||written>=total||written>MAX_PREFIX||previous>=MAX_PREFIX)return false;
        long next=Math.min(MAX_PREFIX,Math.max(FIRST_PROGRESS,previous*4));
        return written>=next;
    }
    /** Snapshot the rolling digest without consuming it. A failed/unsupported
     * snapshot never invalidates the active transfer or trusts staged bytes.
     * The previous durable checkpoint, if any, remains usable. */
    boolean saveProgress(File staging,ResumePolicy.Validator validator,long count,MessageDigest rolling) throws IOException {
        if(rolling==null||validator==null||!validator.valid()||count<=0||count>=validator.total||count>MAX_PREFIX)return false;
        final byte[] digest;
        try{digest=((MessageDigest)rolling.clone()).digest();}
        catch(CloneNotSupportedException unsupported){return false;}
        save(staging,validator,count,digest);
        Record saved=inspect();
        return saved!=null&&saved.count==count&&saved.validator.tag.equals(validator.tag)
                &&saved.validator.resource.equals(validator.resource)&&saved.validator.total==validator.total;
    }
    void discard(){synchronized(CACHE_LOCK){file.delete();}}
    static void prune(File directory){synchronized(CACHE_LOCK){pruneLocked(directory,null,true);}}
    private static void pruneLocked(File directory,File keep,boolean cleanTemporary){
        File[] files=directory.listFiles();if(files==null)return;
        Arrays.sort(files,Comparator.comparingLong(File::lastModified).reversed());
        long now=System.currentTimeMillis(),retained=keep==null?0:keep.length();int count=keep==null?0:1;
        for(File f:files){
            if(f.equals(keep)||!f.isFile())continue;
            if(cleanTemporary&&f.getName().startsWith("checkpoint-")&&f.getName().endsWith(".tmp")){f.delete();continue;}
            if(!f.getName().matches("[0-9a-f]{64}\\.resume"))continue;
            if(now-f.lastModified()>MAX_AGE||f.length()>MAX_PREFIX+2048||count>=2||retained+f.length()>MAX_CACHE){f.delete();continue;}
            retained+=f.length();count++;
        }
    }
}
