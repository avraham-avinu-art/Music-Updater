package com.musicupdater.app;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;

/** Resolve by volume GUID and relative directory, never by an old drive letter. */
record WindowsDestination(String volume,String relative) {
    interface Volumes {
        List<Path> roots();
        String id(Path root)throws IOException;
    }
    static final Pattern GUID=Pattern.compile("(?i)Volume\\{([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\}");
    static final Volumes SYSTEM=new Volumes(){
        public List<Path> roots(){
            return Arrays.stream(File.listRoots()).map(File::toPath).toList();
        }
        public String id(Path root)throws IOException{
            String output=command("mountvol.exe",root.toString(),"/L");
            Matcher m=GUID.matcher(output);
            if(!m.find())throw new IOException("Volume GUID unavailable");
            return m.group(1).toLowerCase(Locale.ROOT);
        }
    };
    WindowsDestination {
        if(volume.isBlank()||Path.of(relative).isAbsolute()||Path.of(relative).normalize().startsWith(".."))
            throw new IllegalArgumentException();
    }
    static String command(String program,String... args)throws IOException{
        List<String> argv=new ArrayList<>();
        argv.add(Path.of(Objects.requireNonNull(System.getenv("SystemRoot")),"System32",program).toString());
        argv.addAll(Arrays.asList(args));
        Process p=new ProcessBuilder(argv).redirectErrorStream(true).start();
        try{
            if(!p.waitFor(4,TimeUnit.SECONDS)||p.exitValue()!=0)throw new IOException("Windows command failed");
            return new String(p.getInputStream().readNBytes(8192),StandardCharsets.ISO_8859_1);
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
        finally{if(p.isAlive())p.destroyForcibly();}
    }
    static void startup(boolean enable)throws IOException{
        String exe=System.getProperty("jpackage.app-path");
        if(exe==null||!Files.isRegularFile(Path.of(exe)))throw new IOException("Install the Windows package first");
        String key="HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
        if(enable)command("reg.exe","add",key,"/v","MusicUpdater","/t","REG_SZ","/d","\""+exe+"\" --startup","/f");
        else command("reg.exe","delete",key,"/v","MusicUpdater","/f");
    }
    static WindowsDestination choose(Path folder,Volumes volumes)throws IOException{
        Path path=folder.toRealPath();
        if(!Files.isDirectory(path)||!Files.isWritable(path))throw new IOException("Folder unavailable");
        for(Path root:volumes.roots())if(path.startsWith(root))
            return new WindowsDestination(volumes.id(root),root.relativize(path).toString());
        throw new IOException("Not a mounted volume");
    }
    Optional<Path> locate(Volumes volumes){
        for(Path root:volumes.roots()){
            try{
                if(!volume.equals(volumes.id(root)))continue;
                Path target=root.resolve(relative).normalize();
                if(!target.startsWith(root)||!Files.isDirectory(target)||!Files.isWritable(target))continue;
                if(target.toRealPath().equals(target))return Optional.of(target);
            }catch(IOException ignored){/* Offline drives must not redirect a write. */}
        }
        return Optional.empty();
    }
    static final class Trigger {
        private boolean waiting;
        synchronized void missed(){waiting=true;}
        synchronized void cancel(){waiting=false;}
        synchronized boolean pending(){return waiting;}
        synchronized Optional<Path> poll(WindowsDestination destination,Volumes volumes){
            if(!waiting||destination==null)return Optional.empty();
            Optional<Path> found=destination.locate(volumes);
            if(found.isPresent())waiting=false;
            return found;
        }
    }
}
