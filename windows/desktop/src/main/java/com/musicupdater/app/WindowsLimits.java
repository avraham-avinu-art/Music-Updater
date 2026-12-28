package com.musicupdater.app;

import java.time.LocalDate;
import java.util.*;
import java.text.Normalizer;
import java.util.regex.Pattern;
import static com.musicupdater.app.WindowsCatalog.Track;

record WindowsLimits(int daily,int monthly,int reset,int maximum,int defer,List<String> words){
    static final long MB=1024L*1024;
    static final WindowsLimits DEFAULT=new WindowsLimits(0,0,1,0,0,List.of());
    static final class Exceeded extends java.io.IOException {}
    private static final Pattern punctuation=Pattern.compile("[^\\p{L}\\p{N}]+"),marks=Pattern.compile("\\p{M}+");
    private static String clean(String s){
        return punctuation.matcher(marks.matcher(Normalizer.normalize(s,Normalizer.Form.NFKD)).replaceAll("").toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
    }
    WindowsLimits{
        if(daily<0||monthly<0||maximum<0||defer<0||reset<1||reset>31)throw new IllegalArgumentException();
        words=words.stream().map(WindowsLimits::clean).filter(s->!s.isBlank()).distinct().toList();
        if(words.size()>100||words.stream().anyMatch(s->s.length()>64))throw new IllegalArgumentException();
    }
    LocalDate monthStart(LocalDate today){
        LocalDate first=today.withDayOfMonth(1);
        if(today.getDayOfMonth()<Math.min(today.lengthOfMonth(),reset))first=first.minusMonths(1);
        return first.withDayOfMonth(Math.min(first.lengthOfMonth(),reset));
    }
    record Usage(long today,long month){}
    long remaining(Usage usage){
        return Math.max(0,Math.min(daily==0?Long.MAX_VALUE:daily*MB-usage.today,monthly==0?Long.MAX_VALUE:monthly*MB-usage.month));
    }
    boolean accept(Track t){
        if(maximum>0&&t.bytes()>maximum*MB)return false;
        if(words.isEmpty())return true;
        String title=" "+clean(t.title())+" ";
        return words.stream().noneMatch(word->title.contains(" "+word+" "));
    }
    List<Track> updates(List<Track> tracks){
        var filtered=tracks.stream().filter(this::accept);
        if(defer>0)filtered=filtered.sorted(Comparator.comparing(t->t.bytes()>defer*MB));
        return filtered.toList();
    }
}
