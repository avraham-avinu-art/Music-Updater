package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.json.*;

/** Transfer into a private sibling file. Publish only validated complete bytes, without replacement. */
final class WindowsDownloads {
    private static final long LIMIT=1024L*1024*1024;
    static boolean supported(String mime){
        return "audio/mpeg".equals(mime)||"audio/mp4".equals(mime);
    }
    static String extension(WindowsCatalog.Track track){
        return "audio/mp4".equals(track.mime())?".m4a":".mp3";
    }
    private static void validate(Path path,WindowsCatalog.Track track)throws IOException{
        if(!supported(track.mime()))throw new IOException("Unsupported media");
        if("audio/mp4".equals(track.mime()))WindowsM4a.verify(path);
        else mp3(path);
    }
    static String resolve(WindowsCatalog.Track track,BooleanSupplier stop)throws IOException{
        if(!"bot".equals(track.source()))return track.url();
        if(!track.id().matches("s:[0-9]{1,12}"))throw new IOException("Bad serial");
        String serial=track.id().substring(2);
        ByteArrayOutputStream payload=new ByteArrayOutputStream();
        WindowsCatalog.transfer("https://shir-bot.ze-kal.top/assets/data/r2/"+(Long.parseLong(serial)%64)+".json",payload,524288,stop);
        return entry(track,new JSONObject(payload.toString(StandardCharsets.UTF_8)),serial);
    }
    static String entry(WindowsCatalog.Track track,JSONObject part,String serial)throws IOException{
        JSONArray row=part.optJSONArray(serial);
        if(row==null||!row.optString(0).matches("[a-f0-9]{32}")||
            (track.identity().isEmpty()?track.revision().isEmpty()||!track.revision().equals(part.optString("revision"))
                :!track.identity().equals(row.optString(0))))throw new IOException("Recording changed");
        if(row.optString(1).matches("[a-f0-9]{32}"))return "https://media.shir-bot.ze-kal.top/download/"+row.getString(1)+".mp3";
        if(row.optString(2).matches("[A-Za-z0-9_-]{10,200}"))return "https://drive.google.com/uc?export=download&id="+row.getString(2);
        throw new IOException("No media");
    }
    static String safeName(String value){
        String clean=value.replaceAll("[\\p{Cntrl}\\p{Cf}<>:\"/\\\\|?*]"," ").replaceAll(" +"," ").trim();
        if(clean.codePointCount(0,clean.length())>140)clean=clean.substring(0,clean.offsetByCodePoints(0,140));
        clean=clean.replaceAll("[. ]+$","");
        if(clean.isEmpty()||clean.matches("(?i)^(con|prn|aux|nul|com[0-9]|lpt[0-9])([.].*)?$"))clean="_"+clean;
        return clean;
    }
    static int frame(int header){
        int version=header>>>19&3,layer=header>>>17&3,bitrate=header>>>12&15,rate=header>>>10&3;
        if(header>>>21!=2047||version==1||layer!=1||bitrate==0||bitrate==15||rate==3)return -1;
        int hz=new int[]{44100,48000,32000}[rate]/(version==3?1:version==2?2:4);
        int kb=(version==3?new int[]{0,32,40,48,56,64,80,96,112,128,160,192,224,256,320}
                :new int[]{0,8,16,24,32,40,48,56,64,80,96,112,128,144,160})[bitrate];
        return (version==3?144000:72000)*kb/hz+((header>>>9)&1);
    }
    static void mp3(Path path)throws IOException{
        try(RandomAccessFile file=new RandomAccessFile(path.toFile(),"r")){
            long start=0;
            if(file.readUnsignedShort()==0x4944&&file.readByte()==0x33){
                int version=file.readUnsignedByte();file.skipBytes(1);int flags=file.readUnsignedByte();
                for(int i=0;i<4;i++){
                    int part=file.readUnsignedByte();
                    if(part>=128)throw new IOException("ID3");
                    start=start*128+part;
                }
                start+=10+(version==4&&(flags&16)!=0?10:0);
            }
            for(int n=0;n<3;n++){
                file.seek(start);
                int length=frame(file.readInt());
                if(length<=0||start+length>file.length())throw new IOException("Invalid audio");
                start+=length;
            }
        }
    }
    static Path publish(Path temp,String base)throws IOException{
        return publish(temp,base,temp.getParent());
    }
    static Path publish(Path temp,String base,Path folder)throws IOException{
        return publish(temp,base,folder,".mp3");
    }
    private static Path publish(Path temp,String base,Path folder,String extension)throws IOException{
        for(int i=1;i<=10000;i++){
            Path target=folder.resolve(safeName(base)+(i==1?"":" ("+i+")")+extension);
            try{return Files.move(temp,target);}
            catch(FileAlreadyExistsException occupied){/* Never replace a user's existing recording. */}
        }
        throw new IOException("Name conflict");
    }
    static boolean playable(Path local,WindowsCatalog.Track track){
        if(local==null||!local.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(extension(track))
                ||!Files.isRegularFile(local,LinkOption.NOFOLLOW_LINKS))return false;
        try{
            if(track.bytes()>0&&Files.size(local)!=track.bytes())return false;
            validate(local,track);return true;
        }catch(IOException e){return false;}
    }
    static Path preview(WindowsCatalog.Track track,BooleanSupplier stop)throws IOException{
        Path temp=Files.createTempFile("MusicUpdater-",extension(track));
        boolean ok=false;
        try{
            try(OutputStream out=Files.newOutputStream(temp)){
                WindowsCatalog.transfer(resolve(track,stop),out,LIMIT,stop);
            }
            validate(temp,track);
            if(stop.getAsBoolean())throw new InterruptedIOException();
            temp.toFile().deleteOnExit();ok=true;
            return temp;
        }finally{if(!ok)Files.deleteIfExists(temp);}
    }
    static Path save(WindowsCatalog.Track track,WindowsDestination destination,WindowsMonths months,BooleanSupplier stop)throws IOException{
        return save(track,destination,months,LIMIT,stop);
    }
    static final class AlreadyPresent extends IOException{}
    static Path save(WindowsCatalog.Track track,WindowsDestination destination,WindowsMonths months,long limit,BooleanSupplier stop)throws IOException{
        return save(track,destination,months,limit,null,stop);
    }
    static Path matchingSong(Path temp,Map<Long,List<Path>> extracted,BooleanSupplier stop)throws IOException{
        if(extracted.isEmpty())return null;
        long length=Files.size(temp);
        for(Path candidate:extracted.getOrDefault(length,List.of())){
            if(stop.getAsBoolean())throw new InterruptedIOException();
            try{
                if(!Files.isRegularFile(candidate,LinkOption.NOFOLLOW_LINKS)||Files.size(candidate)!=length)continue;
                var modified=Files.getLastModifiedTime(candidate);
                if(WindowsCopies.sameContents(candidate,temp,stop)&&Files.size(candidate)==length
                        &&modified.equals(Files.getLastModifiedTime(candidate)))return candidate;
            }catch(InterruptedIOException stopped){throw stopped;}
            catch(IOException unavailable){/* Missing or disconnected album must not suppress a download. */}
        }
        return null;
    }
    static Path save(WindowsCatalog.Track track,WindowsDestination destination,WindowsMonths months,long limit,WindowsReferences references,BooleanSupplier stop)throws IOException{
        return save(track,destination,months,limit,references,Map.of(),stop);
    }
    static Path save(WindowsCatalog.Track track,WindowsDestination destination,WindowsMonths months,long limit,WindowsReferences references,Map<Long,List<Path>> albums,BooleanSupplier stop)throws IOException{
        if(!supported(track.mime()))throw new IOException("Unsupported media");
        String address=resolve(track,stop);
        Path folder=destination.locate(WindowsDestination.SYSTEM).orElseThrow(IOException::new);
        Path temp=Files.createTempFile(folder,".music-updater-",".part");
        try{
            try(OutputStream out=Files.newOutputStream(temp)){
                WindowsCatalog.transfer(address,out,Math.min(limit,LIMIT),stop);
            }
            validate(temp,track);
            if(stop.getAsBoolean())throw new InterruptedIOException();
            if(!destination.locate(WindowsDestination.SYSTEM).filter(folder::equals).isPresent())throw new IOException("Volume disconnected");
            Path existing=matchingSong(temp,albums,stop);
            if(stop.getAsBoolean())throw new InterruptedIOException();
            if(existing!=null)return existing;
            if(references!=null&&references.identical(track,temp,stop))throw new AlreadyPresent();
            Path directory=months.directory(folder,track.date());
            if(stop.getAsBoolean())throw new InterruptedIOException();
            return publish(temp,track.name(),directory,extension(track));
        }finally{
            if(destination.locate(WindowsDestination.SYSTEM).filter(folder::equals).isPresent())Files.deleteIfExists(temp);
        }
    }
}
