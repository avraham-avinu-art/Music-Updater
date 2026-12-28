package com.musicupdater.app;

import java.time.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class PersonalSiteTest {
    @Test public void explicitCatalogWalkContinuesPastForegroundSliceAndRespectsStop()throws Exception{
        AppSettings config=new AppSettings();config.personalSites.add(site);
        java.util.concurrent.atomic.AtomicBoolean cancelled=new java.util.concurrent.atomic.AtomicBoolean();
        List<String> visited=new ArrayList<>();
        SourceRepository repo=new SourceRepository(config,cancelled::get,(url,headers,limit,stop)->{
            visited.add(url);
            int number=url.equals(site.url)?1:Integer.parseInt(url.substring(url.lastIndexOf('/')+1));
            return "<a rel='next' href='"+(number==60?"/list/":"/page/"+(number+1))+"'>next</a>"
                    +"<audio src='/song"+number+".mp3' title='Music'></audio>";
        });
        try{
            repo.buildPersonalCatalog(site,n->{if(n==3)cancelled.set(true);});
            fail("A stopped catalog must not report completion");
        }catch(java.io.InterruptedIOException expected){assertEquals(3,visited.size());}
        cancelled.set(false);visited.clear();
        assertEquals(AppText.personal_catalog_finished,repo.buildPersonalCatalog(site,n->assertEquals(visited.size(),n)));
        assertEquals(60,visited.size());assertEquals(60,new HashSet<>(visited).size());
    }

    @Test public void videoLinksAreNeverQueuedAsPostPages(){
        PersonalSite.Page parsed=site.parsePage(site.url,"<article><h2><a href='/clip.mp4'>movie</a></h2>"
                +"<a rel='bookmark' type='video/webm' href='/movie'>movie</a>"
                +"<a rel='bookmark' href='/release'>album</a>"
                +"<video><a href='/preview.mp3'>preview</a></video><audio src='/song.mp3'></audio></article>",
                ZoneOffset.UTC,true);
        assertEquals(1,parsed.posts.size());
        assertTrue(parsed.posts.contains("https://music.example/release"));
        assertEquals(1,parsed.tracks.size());
    }
    @Test public void editsSurviveReparsedSettingsAndChangedPositions(){
        PersonalSite a=PersonalSite.entered("a.example","A"), b=PersonalSite.entered("b.example","B");
        List<PersonalSite> rows=new ArrayList<>(PersonalSite.parse(PersonalSite.encode(Arrays.asList(a,b))));
        assertNotSame(b,rows.get(1));
        rows.set(PersonalSite.findIndex(rows,b.id),new PersonalSite(b.url,false,b.name));
        assertFalse(rows.get(1).enabled);
        rows.remove(PersonalSite.findIndex(rows,a.id));
        assertEquals(0,PersonalSite.findIndex(rows,b.id));
        rows.remove(PersonalSite.findIndex(rows,b.id));
        assertEquals(-1,PersonalSite.findIndex(rows,b.id));
    }
    private final PersonalSite site=new PersonalSite("https://Music.example/list/#top",true);
    @Test public void restoredSettingsRespectEditionEvenWhenAllPublicSourcesWereEnabled() throws Exception {
        AppSettings configured=new AppSettings();
        configured.sourceBot=configured.sourceShmil=configured.sourceNews=configured.sourceNigun=true;
        AppSettings restored=AppSettings.fromPersistedJson(configured.toJson());
        for(String source:Arrays.asList("bot","shmil","news","nigun")){
            assertEquals(!BuildConfig.PERSONAL_EDITION,restored.sourceEnabled(source));
            assertEquals(!BuildConfig.PERSONAL_EDITION,restored.scanOrder().contains(source));
        }
    }
    @Test public void followsWholeRelationTokensAndHebrewPagination(){
        PersonalSite.Page page=site.parsePage(site.url,
            "<link rel='alternate NEXT' href='/2'><link rel='nextish' href='/bad'>"
            +"<nav aria-label='ניווט עמודים'><a href='/3'>3</a></nav>"
            +"<a rel='nofollow bookmark' href='/song'>Song</a>"
            +"<a rel='next external' href='https://other.example/4'>4</a>",ZoneOffset.UTC,true);
        assertEquals(new LinkedHashSet<>(Arrays.asList("https://music.example/2","https://music.example/3")),page.pages);
        assertEquals(Collections.singleton("https://music.example/song"),page.posts);
    }
    @Test public void recognizesPlayersAndLinksByActualSource(){
        List<Song> songs=site.audio("<article><h2>שיר חדש</h2><time datetime='2026-12-20'></time>"
            +"<audio><source src='../listen?id=2' type='audio/mpeg'></audio></article>"
            +"<a href='/one.mp3'>Listen</a><a href='/one.mp3#again'>again</a>"
            +"<a href='/clip.mp4'>video</a><a href='http://music.example/song.mp3'>unsafe</a>",ZoneOffset.UTC);
        assertEquals(2,songs.size());
        assertEquals("שיר חדש",songs.get(0).title);
        assertEquals("https://music.example/listen?id=2",songs.get(0).url);
        assertEquals(LocalDate.of(2026,12,20).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),songs.get(0).date);
        assertEquals(0,songs.get(1).date);
        assertEquals(site.id,songs.get(1).source);
    }
    @Test public void siteSettingsAreIndependentOfBuiltInPriority() throws Exception {
        AppSettings s=new AppSettings();
        s.personalSites.add(site);
        AppSettings restored=new AppSettings();
        restored.apply(s.toJson());
        assertTrue(restored.sourceEnabled(site.id));
        assertTrue(Store.retainedSearchSource(restored,site.id,""));
        assertFalse(Store.retainedSearchSource(new AppSettings(),site.id,""));
        assertEquals(5,restored.sourceOrder.size());
        if(BuildConfig.PERSONAL_EDITION)assertEquals(Arrays.asList("drive",site.id),restored.scanOrder());
        else assertEquals(6,restored.scanOrder().size());
        assertEquals(site.url,restored.site(site.id).url);
        assertThrows(UserMessage.Input.class,()->PersonalSite.parse(PersonalSite.encode(Arrays.asList(site,site))));
    }
    @Test public void personalCatalogCanBeSearchedWhenAllBuiltInsAreDisabled() throws Exception {
        AppSettings settings=new AppSettings();
        settings.sourceNigun=settings.sourceNews=settings.sourceBot=settings.sourceShmil=settings.driveEnabled=false;
        settings.personalSites.add(site);
        SourceRepository repo=new SourceRepository(settings,()->false,(url,headers,limit,stop)->{
            assertEquals(site.url,url);
            return "<audio src='/first.mp3' title='מנגינה חדשה'></audio>";
        });
        SourceRepository.Result result=repo.search("מנגינה");
        assertEquals(1,result.songs.size());
        assertEquals("https://music.example/first.mp3",result.songs.get(0).url);
        assertTrue(repo.load().songs.isEmpty());
    }
    @Test public void customNameAndPriorityRoundTripAndRemoval() throws Exception {
        PersonalSite a=PersonalSite.entered(" Music.example/list/ "," מוזיקה ");
        assertEquals(site.id,a.id);
        assertEquals("מוזיקה",a.name);
        assertEquals("music.example",PersonalSite.entered("music.example","").name);
        assertThrows(UserMessage.Input.class,()->PersonalSite.entered("http://music.example",""));
        AppSettings settings=new AppSettings();
        settings.personalSites.add(a);
        settings.sourceOrder.add(0,a.id);
        AppSettings copy=AppSettings.fromPersistedJson(settings.toJson());
        assertEquals("מוזיקה",copy.siteLabel(a.id));
        assertEquals(a.id,copy.scanOrder().get(0));
        assertEquals(1,Collections.frequency(copy.scanOrder(),a.id));
        SourceRepository repo=new SourceRepository(copy,()->false,(url,headers,limit,stop)->"<audio src='/demo.mp3' title='מנגינה חדשה'></audio>");
        copy.sourceNigun=copy.sourceNews=copy.sourceBot=copy.sourceShmil=copy.driveEnabled=false;
        SourceRepository.Result result=repo.search("מנגינה");
        assertEquals(a.id,result.statuses.getJSONObject(0).getString("id"));
        assertEquals(a.name,result.statuses.getJSONObject(0).getString("label"));
        copy.apply(new org.json.JSONObject().put("personalSites",new org.json.JSONArray()));
        assertFalse(copy.scanOrder().contains(a.id));
        assertFalse(copy.sourceOrder.contains(a.id));
    }
    @Test public void ignoresPrivateAndNonHttpsAddresses(){
        for(String address:new String[]{"https://127.0.0.1/","https://user:pass@example.org","http://example.org",
                "https://example.local/path","file:///song.mp3","https://[::1]/"})
            assertThrows(UserMessage.Input.class,()->new PersonalSite(address,true));
    }
    @Test public void followsSameSiteListingsAndMusicPostsWithoutCycles() throws Exception {
        AppSettings settings=new AppSettings();
        settings.sourceNigun=settings.sourceNews=settings.sourceBot=settings.sourceShmil=settings.driveEnabled=false;
        settings.personalSites.add(site);
        List<String> calls=new ArrayList<>();
        SourceRepository repo=new SourceRepository(settings,()->false,(url,headers,limit,stop)->{
            calls.add(url);
            if(url.equals(site.url))return "<a rel='next' href='/page2'>2</a><a rel='next' href='https://other.example/page3'>3</a>";
            if(url.endsWith("/page2"))return "<a rel='next' href='/list/'>back</a><article><h2><a href='/post'>title</a></h2></article>";
            if(url.endsWith("/post"))return "<article><time>תאריך גילוי 19/12/2026</time><audio src='/sample.mp3' title='מנגינה מיוחדת'></audio></article>";
            fail(url);return "";
        });
        SourceRepository.Result result=repo.search("מנגינה");
        assertEquals(3,calls.size());
        assertEquals(1,result.songs.size());
        assertEquals(LocalDate.of(2026,12,19).atStartOfDay(ZoneId.of("Asia/Jerusalem")).toInstant().toEpochMilli(),result.songs.get(0).date);
    }
    @Test public void metadataWithoutDateIsRetained(){
        List<Song> songs=site.audio("<article><h2>שם השיר</h2><span class='artist'>מבצע</span>"
                +"<span class='duration'>03:21</span><audio src='/sample.mp3'></audio></article>",ZoneOffset.UTC);
        assertEquals("מבצע",songs.get(0).artist);
        assertEquals(201000,songs.get(0).durationMs);
        assertEquals(0,songs.get(0).date);
        assertEquals(0,PersonalSite.date("31.02.2026",ZoneOffset.UTC));
    }
    @Test public void datesUseSiteEvidenceAndIncludeBothEndsOfRange() throws Exception {
        AppSettings settings=new AppSettings();
        settings.sourceNigun=settings.sourceNews=settings.sourceBot=settings.sourceShmil=settings.driveEnabled=false;
        settings.personalSites.add(site);
        SourceRepository repo=new SourceRepository(settings,()->false,(url,headers,limit,stop)->
            "<article><time datetime='2025-01-05'></time><audio src='/first.mp3'></audio></article>"
            +"<article><time>06/01/2025</time><audio src='/second.mp3'></audio></article>"
            +"<article><time>07/01/2025</time><audio src='/third.mp3'></audio></article>"
            +"<article><audio src='/undated.mp3'></audio></article>");
        String request=SongSearch.parseRequest(new org.json.JSONObject().put("mode","dates")
                .put("dateFrom","2025-01-05").put("dateTo","2025-01-06"));
        List<Song> rows=repo.search(request).songs;
        assertEquals(2,rows.size());
        assertTrue(rows.stream().anyMatch(row->row.fileName.equals("first.mp3")));
        assertTrue(rows.stream().anyMatch(row->row.fileName.equals("second.mp3")));
    }
}
