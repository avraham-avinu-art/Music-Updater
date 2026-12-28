package com.musicupdater.app;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.*;

/** A read-only walk. Use directory metadata and never open media or follow links. */
final class WindowsFolderScan {
    record Result(List<String> paths,int inaccessible,boolean stopped){}
    static Result scan(Path root,BooleanSupplier stop,IntConsumer progress)throws IOException{
        return scan(root,stop,progress,null);
    }
    static Result scan(Path root,BooleanSupplier stop,IntConsumer progress,Consumer<WindowsCopies.Stamp> collect)throws IOException{
        if(!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))throw new NoSuchFileException(root.toString());
        List<String> paths=new ArrayList<>();
        class Walker extends SimpleFileVisitor<Path>{
            int errors;
            FileVisitResult next(){
                return stop.getAsBoolean()?FileVisitResult.TERMINATE:FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult preVisitDirectory(Path path,BasicFileAttributes attr){
                if(attr.isOther()||attr.isSymbolicLink())return FileVisitResult.SKIP_SUBTREE;
                return next();
            }
            @Override public FileVisitResult visitFile(Path path,BasicFileAttributes attr){
                if(stop.getAsBoolean())return FileVisitResult.TERMINATE;
                if(attr.isRegularFile()&&!attr.isOther()&&attr.size()>0&&audioName(path)){
                    Path absolute=path.toAbsolutePath().normalize();
                    paths.add(absolute.toString());
                    if(collect!=null)collect.accept(new WindowsCopies.Stamp(absolute,attr));
                    if(paths.size()%256==0)progress.accept(paths.size());
                }
                return next();
            }
            @Override public FileVisitResult visitFileFailed(Path path,IOException problem)throws IOException{
                if(path.equals(root))throw problem;
                errors++;return next();
            }
            @Override public FileVisitResult postVisitDirectory(Path dir,IOException problem){
                if(problem!=null)errors++;
                return next();
            }
        }
        Walker walker=new Walker();
        Files.walkFileTree(root,walker);
        return new Result(List.copyOf(paths),walker.errors,stop.getAsBoolean());
    }
    static boolean audioName(Path path){
        String name=path.getFileName().toString().toLowerCase(Locale.ROOT);
        int pos=name.lastIndexOf('.');
        return pos>0&&switch(name.substring(pos+1)){
            case "mp3","flac","wav","m4a","ogg","opus","aac","wma" -> true;
            default -> false;
        };
    }
    static String[] combine(Collection<String> downloads,List<String> scanned){
        Set<Path> unique=new LinkedHashSet<>();
        for(String entry:downloads){
            Path file=Path.of(entry).toAbsolutePath().normalize();
            if(audioName(file)&&Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))unique.add(file);
        }
        for(String path:scanned)unique.add(Path.of(path));
        return unique.stream().map(Path::toString).toArray(String[]::new);
    }
}
