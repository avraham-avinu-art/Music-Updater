package com.musicupdater.app;

import org.jsoup.Jsoup;
import org.junit.Test;
import java.time.Instant;
import static org.junit.Assert.*;

public class NewsWindowTest {
    @Test public void israelDayAndUndatedPostsSurviveBothClockOffsets(){
        for(String[] example:new String[][]{
                {"2026-12-24","2026-12-23T14:00:00-08:00","2026-12-23T22:00:00Z"},
                {"2026-06-24","2026-06-23T14:00:00-07:00","2026-06-23T21:00:00Z"}}){
            long start=Instant.parse(example[2]).toEpochMilli();
            assertEquals(start,SourceRepository.parseDate(example[0]));
            String page="<div><time datetime='"+example[1]+"'></time></div><div></div>"
                +"<div><time datetime='"+Instant.ofEpochMilli(start-1)+"'></time></div>"
                +"<div><time datetime='"+Instant.ofEpochMilli(start+86400000)+"'></time></div>";
            SourceRepository.NewsWindow w=new SourceRepository.NewsWindow(Jsoup.parse(page).select("div"),start,start+86399999);
            assertEquals(start-1,w.earliest);
            assertEquals(2,w.posts.size());
            assertEquals(start,w.dates.get(w.posts.first()).longValue());
            assertEquals(0,w.dates.get(w.posts.last()).longValue());
        }
    }
    @Test public void bothPublicationFormatsUseOnlyIsraelDay(){
        for(String source:new String[]{"news","nigun"}){
            for(String value:new String[]{"2026-12-24T13:14:00-08:00","2026-12-24T13:14:48.081-08:00","2026-12-23T23:30:00Z"}){
                Song song=new Song();song.source=source;song.dateKind="publication";
                song.date=SourceRepository.parseDate(value);
                CatalogRecordPolicy.publicationDay(song);
                assertEquals(Instant.parse("2026-12-23T22:00:00Z").toEpochMilli(),song.date);
            }
        }
    }
}
