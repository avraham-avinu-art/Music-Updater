package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static com.musicupdater.app.WindowsView.tr;

enum WindowsMonths {
    NONE,GREGORIAN,HEBREW;

    static WindowsMonths load(String name){
        try{return valueOf(name);}catch(IllegalArgumentException e){return NONE;}
    }
    private static final class Hebrew {
        static final NavigableMap<Integer,Integer> years=new TreeMap<>();
        static final NavigableMap<Integer,String> names=read();
        private static NavigableMap<Integer,String> read(){
            TreeMap<Integer,String> names=new TreeMap<>();
            try(var in=new DataInputStream(Objects.requireNonNull(WindowsMonths.class.getResourceAsStream("/hebrew-months.bin")))){
                while(true){
                    int day;
                    try{day=in.readInt();}catch(EOFException done){break;}
                    int year=in.readInt(),month=in.readUnsignedByte();
                    years.put(day,year);
                    names.put(day,tr("month_"+month)+" "+HebrewYearFormatter.format(year));
                }
                return names;
            }catch(IOException ex){throw new UncheckedIOException(ex);}
        }
    }
    static NavigableMap<Integer,Integer> years(){return Collections.unmodifiableNavigableMap(Hebrew.years);}
    static String monthLabel(int start){return Hebrew.names.get(start);}
    static String date(LocalDate day,boolean hebrew){
        long n=day.toEpochDay();
        if(hebrew&&n>=0&&n<Hebrew.names.lastKey()){
            var month=Hebrew.names.floorEntry((int)n);
            return HebrewYearFormatter.format(1+(int)n-month.getKey())+" "+month.getValue();
        }
        return DateTimeFormatter.ofPattern("dd/MM/uuuu",Locale.ROOT).format(day);
    }
    String folder(long timestamp){
        if(this==NONE)return "";
        if(timestamp<=0)return tr("undated");
        LocalDate day=Instant.ofEpochMilli(timestamp).atZone(WindowsCatalog.ZONE).toLocalDate();
        if(this==GREGORIAN)return DateTimeFormatter.ofPattern("MM-uuuu",Locale.ROOT).format(day);
        long n=day.toEpochDay();
        if(n<0||n>=Hebrew.names.lastKey())return tr("undated");
        return Hebrew.names.floorEntry((int)n).getValue();
    }
    Path directory(Path root,long timestamp)throws IOException{
        if(this==NONE)return root;
        Path dir=root.resolve(folder(timestamp));
        try{Files.createDirectory(dir);}catch(FileAlreadyExistsException exists){/* validate below */}
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)
                ||!dir.toRealPath().getParent().equals(root.toRealPath()))throw new IOException("Invalid month directory");
        return dir;
    }
}
