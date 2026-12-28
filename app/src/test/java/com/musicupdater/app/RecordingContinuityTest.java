package com.musicupdater.app;

import org.junit.Test;
import org.json.JSONArray;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.Assert.*;

public final class RecordingContinuityTest {
    private static Song song(String id){
        Song s=new Song();
        s.id=id;s.source="bot";s.title="עולו";s.artist="אהרן רזאל";
        s.durationMs=258821;s.size=2097152;s.url="https://example.org/"+id;
        return s;
    }

    @Test public void mixedSearchReusesProfilesWithoutChangingReviewedGroups(){
        List<Song> input=Arrays.asList(song("a"),song("b"),song("c"),song("d"));
        input.get(3).title="עולו (הופעה חיה)";
        Map<String,String> ready=new HashMap<>();
        ready.put("a","1");ready.put("b","2");
        for(int pass=0;pass<3;pass++){
            List<RecordingGroups.Membership> expected=RecordingGroups.compile(input,ready);
            List<RecordingGroups.Membership> actual=MusicIdentity.withBatchMatchers(()->{
                Map<Song,MusicIdentity.Profile> cached=new IdentityHashMap<>();
                for(Song item:input)cached.put(item,CatalogAnalysis.profile(item));
                return MusicIdentity.withBatchMatchers(()->RecordingGroups.compile(input,ready,Collections.emptyMap(),cached));
            });
            assertEquals(input.size(),actual.size());
            assertNotEquals(actual.get(0).smart,actual.get(1).smart);
            for(int n=0;n<input.size();n++){
                assertSame(input.get(n),actual.get(n).song);
                assertEquals(expected.get(n).smart,actual.get(n).smart);
                assertEquals(expected.get(n).exact,actual.get(n).exact);
            }
            ready.put(pass==0?"c":"d",pass==0?"1":"3");
        }
    }

    // A comma separates explicit performances. Each argument is an independent review.
    private static void apply(List<BuildDuplicateIndex.Membership> rows,String... reviews) throws Exception {
        JSONArray data=new JSONArray();
        for(String review:reviews){
            JSONArray recordings=new JSONArray();
            for(String recording:review.split(",")){
                JSONArray files=new JSONArray();
                for(char id:recording.toCharArray())
                    files.put(new JSONArray(Arrays.asList("bot",String.valueOf(id),2097152)));
                recordings.put(new org.json.JSONObject().put("files",files));
            }
            data.put(new org.json.JSONObject().put("recordings",recordings));
        }
        Path file=Files.createTempFile("reviews",".json");
        try{
            Files.write(file,data.toString().getBytes(StandardCharsets.UTF_8));
            BuildDuplicateIndex.reviewed(rows,file);
        }finally{Files.deleteIfExists(file);}
    }

    @Test public void independentApprovalsRetainEveryMirrorInAnyOrder() throws Exception {
        List<Song> songs=Arrays.asList(song("a"),song("b"),song("c"),song("d"),song("e"));
        for(int i=0;i<120;i++){
            Collections.shuffle(songs,new Random(i));
            var rows=BuildDuplicateIndex.compile(songs);
            var before=new ArrayList<>(rows);
            if(i%2==0)apply(rows,"ad","be");else apply(rows,"eb","da");
            BuildDuplicateIndex.verifyContinuity(before,rows,Collections.emptyMap(),Collections.emptySet());
            assertEquals(1,rows.stream().map(m->m.smart).distinct().count());
            assertEquals(5,rows.stream().map(m->m.exact).distinct().count());
        }
    }

    @Test public void overlappingApprovalsJoinButExplicitSeparationSurvives() throws Exception {
        for(boolean reverse:new boolean[]{true,false}){
            var rows=new ArrayList<BuildDuplicateIndex.Membership>();
            for(int i=0;i<5;i++)rows.add(new BuildDuplicateIndex.Membership(song("abcde".substring(i,i+1)),i+1,i+1));
            if(reverse)apply(rows,"de","bc","ab,d");else apply(rows,"ab,d","bc","de");
            assertEquals(rows.get(0).smart,rows.get(2).smart);
            assertEquals(rows.get(3).smart,rows.get(4).smart);
            assertNotEquals(rows.get(0).smart,rows.get(4).smart);
        }
    }

    @Test public void inconsistentEvidenceStopsBuild() throws Exception {
        var rows=BuildDuplicateIndex.compile(Arrays.asList(song("a"),song("b"),song("c")));
        try{apply(rows,"a,c","ab","bc");fail("Contradictory review accepted");}
        catch(IllegalStateException expected){assertTrue(expected.getMessage().contains("Conflicting"));}
    }

    @Test public void addedFileCannotBreakAnchorsAndChangedEvidenceExpires(){
        Song a=song("a"),b=song("b"),c=song("c");
        b.artist="יוסף שמיר";b.title="שיר אחר";
        Map<String,String> anchors=new HashMap<>();
        anchors.put(PreparedDuplicates.basis(a),"previous");
        anchors.put(PreparedDuplicates.basis(b),"previous");
        for(List<Song> input:Arrays.asList(Arrays.asList(a,b,c),Arrays.asList(b,a,c))){
            var rows=RecordingGroups.compile(input,Collections.emptyMap(),anchors);
            assertEquals(rows.get(0).smart,rows.get(1).smart);
            assertNotEquals(rows.get(0).exact,rows.get(1).exact);
        }
        b.revision="new";
        var changed=RecordingGroups.compile(Arrays.asList(a,b,c),Collections.emptyMap(),anchors);
        assertNotEquals(changed.get(0).smart,changed.get(1).smart);
    }

    @Test public void kingKeepsShmilWhenTheAlternateCreditArrives(){
        Song bot=song("s:70983"),news=song("h:b32eb6e3c59dad971ec4b585");
        Song shmil=song("shmil:165"),nigun=song("n:k1war8");
        bot.artist=nigun.artist=shmil.artist="זרילי ווערצבערגער";
        news.artist="זרילי ורצברגר";
        bot.title=news.title=nigun.title="מלך";shmil.title="מלך.mp3";
        news.source="news";shmil.source="shmil";nigun.source="nigun";
        bot.durationMs=229831;nigun.durationMs=229878;news.durationMs=229760;shmil.durationMs=230000;
        bot.size=nigun.size=9269612;news.size=9293091;shmil.size=0;
        bot.date=1757840400000L;nigun.date=1757878880000L;news.date=1758029220000L;shmil.date=1757797200000L;
        assertTrue(CatalogDuplicateMatch.compatible(news,CatalogAnalysis.profile(news),shmil,CatalogAnalysis.profile(shmil)));
        for(List<Song> input:Arrays.asList(Arrays.asList(bot,nigun,shmil),Arrays.asList(news,bot,nigun,shmil),
                Arrays.asList(shmil,nigun,bot,news))){
            var rows=BuildDuplicateIndex.compile(input);
            assertEquals(input.size()-1,UpdateQueue.alternativeIds(input,new AppSettings()).size());
            assertEquals(1,rows.stream().map(m->m.smart).distinct().count());
        }
    }

    @Test public void acousticLinksIncludeApprovedMembersAndRespectSeparations() throws Exception {
        Path dir=Files.createTempDirectory("review-links");
        Path review=dir.resolve("review.json"),links=dir.resolve("recording-links.json");
        try{
            Song a=song("a"),b=song("b"),c=song("c");
            var refs=new JSONArray();
            for(Song s:Arrays.asList(a,b,c))
                refs.put(new JSONArray(Arrays.asList(s.source,s.id,s.url,s.revision,s.size,s.artist,s.title,s.botIdentity)));
            var pairs=new JSONArray();
            for(int i=0;i<3;i++)for(int j=i+1;j<3;j++)
                pairs.put(new JSONArray().put(refs.get(i)).put(refs.get(j)));
            Files.write(links,pairs.toString().getBytes(StandardCharsets.UTF_8));
            String json="[{'recordings':[{'files':[['bot','a',2097152]]},{'files':[['bot','c',2097152]]}]}]";
            Files.write(review,json.replace((char)39,'"').getBytes(StandardCharsets.UTF_8));
            for(List<Song> input:Arrays.asList(Arrays.asList(a,b,c),Arrays.asList(c,b,a))){
                var rows=new ArrayList<BuildDuplicateIndex.Membership>();
                for(Song s:input)rows.add(new BuildDuplicateIndex.Membership(s,rows.size()+1,rows.size()+1));
                BuildDuplicateIndex.resolve(rows,review,Collections.emptyMap());
                int ai=input.indexOf(a),ci=input.indexOf(c);
                assertEquals(rows.get(ai).smart,rows.get(1).smart);
                assertNotEquals(rows.get(ai).smart,rows.get(ci).smart);
            }
        }finally{Files.deleteIfExists(links);Files.deleteIfExists(review);Files.deleteIfExists(dir);}
    }

    @Test public void guardRejectsUnexpectedLoss(){
        var before=BuildDuplicateIndex.compile(Arrays.asList(song("a"),song("b")));
        var after=new ArrayList<>(before);
        after.set(1,new BuildDuplicateIndex.Membership(before.get(1).song,100,before.get(1).exact));
        try{BuildDuplicateIndex.verifyContinuity(before,after,Collections.emptyMap(),Collections.emptySet());fail();}
        catch(IllegalStateException expected){assertTrue(expected.getMessage().contains("bot/b"));}
    }
}
