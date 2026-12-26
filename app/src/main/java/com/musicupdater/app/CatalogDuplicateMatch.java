package com.musicupdater.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One conservative recording comparison for host compilation and incremental
 * device grouping. Extra keys are retrieval hints, never duplicate decisions.
 * Original source names and exact file identities are not rewritten.
 */
final class CatalogDuplicateMatch {
    private static final Pattern YEAR=Pattern.compile(
            "(?<![\\p{L}\\d])(?:19\\d\\d|20\\d\\d|ה?תש(?:[יכלמנסעפצ][א-ט]?|[א-ט]|ט[וז]))(?![\\p{L}\\d])");
    private static final Pattern QUOTES=Pattern.compile("[\"״׳'’‘“”]");
    private static final Pattern TRACK=Pattern.compile("^\\d{1,3} +");
    private static final Pattern NOISE=Pattern.compile(
            "(?<!\\S)(?:רצועה אחת ברצפ|רצועה אחת רצופה|עמ|בדואט|חדש|סינגל|בכורה|מחדש|בביצוע|ביחד|קאבר|מגיש|לכבוד|משיק|משחרר|לזכר|בגירסת|בגרסת|הקליפ|הרשמי|שיר|מרגש|הזמר|720p|1080p)(?!\\S)");
    private static final Pattern PREFIX=Pattern.compile("(?<!\\S)[וה](?=[א-ת]{3})");
    private static final Pattern SPELLING=Pattern.compile("(?<=[א-ת])[יו](?=[א-ת])");
    private static final Pattern SPACE=Pattern.compile(" +");
    private static final Pattern DIGITS=Pattern.compile("\\d+");
    private static String clean(String value){
        String text=MusicIdentity.normalize(MusicIdentity.batchMatcher(QUOTES,value).replaceAll(""));
        return MusicIdentity.batchMatcher(SPACE,MusicIdentity.batchMatcher(NOISE,text).replaceAll("")).replaceAll(" ").trim();
    }
    private static String loose(String text){
        return MusicIdentity.batchMatcher(SPELLING,MusicIdentity.batchMatcher(PREFIX,text).replaceAll("")).replaceAll("").replace(" ","");
    }
    static final class Recording {
        final String title,artist;
        final Set<String> hebrew=new LinkedHashSet<>(),civil=new LinkedHashSet<>();
        Recording(String raw,String credit){
            raw=RecordingText.filename(raw);
            Matcher years=MusicIdentity.batchMatcher(YEAR,MusicIdentity.batchMatcher(QUOTES,raw).replaceAll(""));
            while(years.find()){
                String y=years.group();
                if(Character.isDigit(y.charAt(0)))civil.add(y);
                else hebrew.add(y.startsWith("ה")?y.substring(1):y);
            }
            artist=clean(credit);
            String text=MusicIdentity.batchMatcher(TRACK,clean(years.replaceAll(" "))).replaceFirst("");
            if(!artist.isEmpty()){
                if(text.startsWith(artist+" "))text=text.substring(artist.length()+1);
                else if(text.endsWith(" "+artist))text=text.substring(0,text.length()-artist.length()-1);
            }
            // A year or a promotional word may itself be the entire title.
            title=text.isEmpty()?MusicIdentity.normalize(raw):MusicIdentity.batchMatcher(TRACK,text).replaceFirst("");
        }
        boolean conflicts(Recording other){
            return (!civil.isEmpty()&&!other.civil.isEmpty()&&!civil.equals(other.civil))
                    ||(!hebrew.isEmpty()&&!other.hebrew.isEmpty()&&!hebrew.equals(other.hebrew));
        }
    }
    private static Recording recording(Song s){return new Recording(s.title,s.artist);}
    // Only positive signals. Resolve competing matches (e.g. an undated
    // edition) using the strongest individual observation in each group.
    // A publication inside an archive month corroborates similar audio.
    // The first day of that interval alone is not a precise release date.
    static boolean recentRelease(Song a,Song b,boolean similarTime){
        if(!nearDate(a,b))return false;
        boolean ma="archive-month".equals(a.dateKind),mb="archive-month".equals(b.dateKind);
        if(!ma&&!mb)return Math.abs(a.date-b.date)<=10L*86400000;
        if(!similarTime||ma==mb)return false;
        Song month=ma?a:b,other=ma?b:a;
        return other.date>=month.date&&other.date<=month.dateEnd;
    }
    private static boolean nearDate(Song a,Song b){
        return a.date>0&&b.date>0&&!Song.ARCHIVE_ARRIVAL.equals(a.dateKind)
                &&!Song.ARCHIVE_ARRIVAL.equals(b.dateKind)&&Math.abs(a.date-b.date)<=31L*86400000;
    }
    private static boolean closeAudio(Song a,Song b){
        return a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<=5000;
    }
    static int evidence(Song a,Song b){
        long x=a.catalogSize(),y=b.catalogSize();
        int score=0;
        if(a.size>0&&a.size==b.size)score+=5;
        else if(x>0&&y>0&&Math.abs(x-y)<=Math.max(x,y)/10)score+=2;
        if(a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<=10000)
            score+=Math.abs(a.matchingDuration()-b.matchingDuration())<=1000?8:closeAudio(a,b)?7:6;
        if(nearDate(a,b))score+=recentRelease(a,b,closeAudio(a,b))?6:2;
        return score;
    }
    private static final Pattern PERFORMANCE=Pattern.compile("(?iu)(?<![א-תa-z])(?:live|לייב|בלייב|בהופעה|קאבר|cover)(?![א-תa-z])");
    private static boolean performance(String title){return PERFORMANCE.matcher(title).find();}
    // Track prefixes, repeated performer names and an omitted year must not
    // let an unrelated upload win just because it is a few seconds closer.
    private static boolean creditedTitle(Recording left, Recording right) {
        return left.artist.length() >= 3 && left.artist.equals(right.artist)
                && left.title.length() >= 7 && left.title.equals(right.title)
                && !left.conflicts(right) && MusicIdentity.nonGenericTitle(left.title);
    }
    static int priority(Song a,Song b){
        int score=evidence(a,b);
        if (closeAudio(a,b) && creditedTitle(recording(a),recording(b))) score+=24;
        // Prefer matching performance descriptors before attaching an
        // unmarked caption to a live performance or cover.
        if(performance(a.title)==performance(b.title))score+=12;
        String x=clean(a.title).replace(" ",""),y=clean(b.title).replace(" ","");
        if(!x.isEmpty()&&x.equals(y)){
            score+=4;
            if(!a.artist.isEmpty()&&clean(a.artist).equals(clean(b.artist)))score+=4;
        }
        return score;
    }
    static int bestEvidence(Song incoming,List<Song> group){
        int best=-1;
        for(Song member:group)best=Math.max(best,priority(incoming,member));
        return best;
    }
    private static boolean support(Song a,Song b){return evidence(a,b)>0;}
    private static final Pattern ARTIST_SEPARATOR=Pattern.compile(
            "(?iu)\\s*[,;،&+/|]\\s*|\\s+(?:feat\\.?|ft\\.?|featuring|יחד עם|עם|בדואט|מארח(?:ת|ים)? את|מארח(?:ים)?|בהשתתפות|ו-|x|vs\\.?|ו)\\s+");
    // A conjunction attached to a second Hebrew full name is common in credits.
    // Do not split an ordinary two-word name or an arbitrary word containing vav.
    private static final Pattern JOINED_ARTIST=Pattern.compile(
            "^(.+?\\s+\\S+)\\s+ו([א-ת]{2,}\\s+\\S+(?:\\s+\\S+)*)$");
    private static final Pattern HEBREW=Pattern.compile("[א-ת]+");
    private CatalogDuplicateMatch(){}

    static List<String> names(String raw){
        if(raw==null||raw.isEmpty()||raw.length()>512||MusicIdentity.websiteCredit(raw))return Collections.emptyList();
        LinkedHashSet<String> names=new LinkedHashSet<>();
        String[] pieces=ARTIST_SEPARATOR.split(raw.trim(),-1);
        if(pieces.length>12)return Collections.emptyList();
        for(int i=0;i<pieces.length;i++){
            String part=pieces[i].trim();
            if(i>0&&part.matches("^ו[א-ת]{2,}\\s+.+$"))part=part.substring(1);
            Matcher joined=MusicIdentity.batchMatcher(JOINED_ARTIST,part);
            if(joined.matches()){
                addName(names,joined.group(1));addName(names,joined.group(2));
            }else addName(names,part);
        }
        return new ArrayList<>(names);
    }
    private static void addName(Set<String> names,String raw){
        String name=clean(raw);
        if(name.replace(" ","").length()>=3&&!name.equals("אמנימ שונימ")&&!name.equals("לא ידוע")
                &&!name.equals("various artists")&&!name.equals("unknown artist"))names.add(name);
    }
    // Keep the first name literal and only permit a limited insertion/deletion
    // of medial Hebrew spelling letters in the surname. Never drop consonants.
    private static String weakName(String name){
        String[] words=name.split(" ");
        if(words.length!=2||!MusicIdentity.batchMatcher(HEBREW,words[0]).matches()||!MusicIdentity.batchMatcher(HEBREW,words[1]).matches()
                ||words[0].length()<2||words[1].length()<3||words[1].length()>20)return "";
        String last=words[1];
        String skeleton=last.substring(0,1)+last.substring(1).replaceAll("[אעוי]","");
        return skeleton.length()>=3?words[0]+" "+skeleton:"";
    }
    private static boolean sameArtist(String a,String b){
        if(a.equals(b))return true;
        String weak=weakName(a);
        return !weak.isEmpty()&&weak.equals(weakName(b))&&Math.abs(a.length()-b.length())<=2;
    }
    private static int overlap(List<String> a,List<String> b){
        // Credits are a list, not one string. Prefer exact matches before a
        // spelling fallback and never count a person twice.
        boolean[] used=new boolean[b.size()],matched=new boolean[a.size()];
        int count=0;
        for(int i=0;i<a.size();i++)for(int j=0;j<b.size();j++)if(!used[j]&&a.get(i).equals(b.get(j))){
            used[j]=true;matched[i]=true;count++;break;
        }
        for(int i=0;i<a.size();i++)if(!matched[i])for(int j=0;j<b.size();j++)if(!used[j]&&sameArtist(a.get(i),b.get(j))){
            used[j]=true;count++;break;
        }
        return count;
    }
    // A common content word near the release date can retrieve aliases
    // even if both artist fields were parsed differently. Require a separate
    // title/duration hit and full validation before grouping.
    static void addReleaseHints(Set<String> keys,Song song){
        if(song.date<=0||Song.ARCHIVE_ARRIVAL.equals(song.dateKind)||"archive-month".equals(song.dateKind))return;
        long bucket=song.date/(10L*86400000);
        String term="";
        for(String word:terms(song.title+" "+song.artist)){
            if(word.length()>=4&&(word.length()>term.length()
                    ||word.length()==term.length()&&word.compareTo(term)<0))term=word;
        }
        if(term.isEmpty())return;
        keys.add("a:release:"+term+":"+bucket);
        keys.add("a:release:"+term+":"+(bucket+1));
    }
    static void addDurationHints(Set<String> keys,long duration){
        if(duration<=0)return;
        long bucket=duration/10000;
        keys.add("t:duration:"+bucket);
        keys.add("t:duration:"+(bucket+1));
    }
    static Set<String> artistKeys(Song song,MusicIdentity.Profile profile){
        Set<String> original=MusicIdentity.candidateArtistKeys(profile);
        if(CompressedFile.is(song))return original;
        List<String> names=names(song.artist);

        Set<String> keys=new LinkedHashSet<>(original);
        addArtistHints(keys,song.title,song.artist,names);
        addReleaseHints(keys,song);
        if(song.size>0&&song.matchingDuration()>0)keys.add("a:bytes:"+song.size);
        if(song.matchingDuration()>60000&&song.title.matches("[א-ת ]{5,}")&&song.catalogSize()>0)keys.add("a:caption:"+clean(song.title));
        for(String name:names){
            keys.add("a:recording:"+name);
            String weak=weakName(name);if(!weak.isEmpty())keys.add("a:recording-weak:"+weak);
        }
        return keys;
    }
    static void addArtistHints(Set<String> keys,String title,String artist){
        addArtistHints(keys,title,artist,names(artist));
    }
    private static void addArtistHints(Set<String> keys,String title,String artist,List<String> people){
        RecordingText.artistHints(keys,title,artist);
        String core=consonants(caption(artist));
        if(core.length()>=3)keys.add("a:spelling:"+core);
        for(String token:core.split(" "))if(token.length()>=3)keys.add("a:credit-word:"+token);
        if(!artist.isEmpty()){
            keys.add("a:field:"+clean(artist));
            keys.add("a:field:"+clean(title));
            if(title.matches("[a-zA-Z ]{12,}"))keys.add("a:english:"+clean(title));
            String caption=displayCore(title);
            if(caption.length()>=4)keys.add("a:caption-core:"+loose(caption));
        }
        if(title.contains("מחדשים את")||people.size()>1&&artist.contains("מקהלת")){
            String credit=title.contains("מחדשים את")?title.substring(0,title.indexOf("מחדשים את")):artist;
            for(String word:terms(credit))if(word.length()>=4)keys.add("a:guest:"+word);
        }
        SingerCredits.hints(keys,title,artist);
        String name=clean(artist);
        if(!name.isEmpty())keys.add("a:credit:"+loose(name));
        else if(!title.isEmpty())keys.add("a:unsigned:"+loose(new Recording(title,artist).title));
        for(String part:people)keys.add("a:person:"+loose(part));
    }
    static void addTitleHints(Set<String> keys,String title,String artist){
        RecordingText.titleHints(keys,title,artist);
        String normalized=caption(title);
        if(!normalized.isEmpty())keys.add("t:edition:"+normalized);
        String key=loose(new Recording(title,artist).title);
        String caption=displayCore(title);
        if(caption.length()>=4)keys.add("t:caption:"+loose(caption));
        if(!key.isEmpty())keys.add("t:clean:"+key);
    }
    static Set<String> titleKeys(Song song,MusicIdentity.Profile profile){
        Set<String> original=MusicIdentity.candidateTitleKeys(profile);
        if(CompressedFile.is(song))return original;
        Set<String> keys=new LinkedHashSet<>(original);
        addTitleHints(keys,song.title,song.artist);
        // Coarse adjacent duration buckets only retrieve candidates. Matching
        // still requires independent evidence from the performer and title.
        addDurationHints(keys,song.matchingDuration());
        String base=recording(song).title;
        if(!base.isEmpty())keys.add("t:recording:"+base);
        String hint=loose(base);
        if(!hint.isEmpty())keys.add("t:clean:"+hint);
        String core=recordingCore(song,base);
        if(!core.isEmpty())keys.add("t:recording-full:"+core);
        String normalized=MusicIdentity.normalize(song.title);
        if(MusicIdentity.nonGenericTitle(normalized))keys.add("t:recording-exact:"+normalized);
        if(!core.isEmpty()){
            String[] words=core.split(" ");
            if(words.length>=2)keys.add("t:recording-prefix:"+words[0]+" "+words[1]);
        }
        return keys;
    }
    private static String recordingCore(Song song,String base){
        if(song.matchingDuration()>=600000&&base.startsWith("סט "))base=base.substring(3);
        if(song.matchingDuration()>=600000&&base.startsWith("א "))base=base.substring(2);
        return base.replace(" ","").length()>=7?base:"";
    }
    private static List<String> editionNumbers(String core){
        List<String> result=new ArrayList<>();
        Matcher digits=MusicIdentity.batchMatcher(DIGITS,core);
        while(digits.find())result.add(digits.group());
        return result;
    }
    private static boolean matchingDescription(Song a,Song b){
        if(!support(a,b))return false;
        List<String> an=names(a.artist),bn=names(b.artist);
        if(an.isEmpty()||!new LinkedHashSet<>(an).equals(new LinkedHashSet<>(bn)))return false;
        String ac=recordingCore(a,recording(a).title),bc=recordingCore(b,recording(b).title);
        if(ac.isEmpty()||bc.isEmpty())return false;
        if(ac.equals(bc))return true;
        String shorter=ac.length()<=bc.length()?ac:bc,longer=ac.length()<=bc.length()?bc:ac;
        String expanded=ac.length()<=bc.length()?b.title:a.title;
        if(longer.contains("תקציר")||longer.contains("טעימה")||longer.contains("טריילר"))return false;
        boolean marked=expanded.contains(" - ")||expanded.contains(" – ")||expanded.contains(" — ")||expanded.contains(" | ")||expanded.contains("(");
        return shorter.replace(" ","").length()>=8&&shorter.split(" ").length>=2
                &&longer.startsWith(shorter+" ")&&editionNumbers(ac).equals(editionNumbers(bc))
                &&(Math.min(a.matchingDuration(),b.matchingDuration())>=600000||marked);
    }
    // Two independently supported matches can resolve a missing credit.
    // This never overrides contradictory years, editions, or explicit versions.
    static boolean corroborated(Song a,MusicIdentity.Profile ap,Song b,MusicIdentity.Profile bp){
        if(CompressedFile.is(a)||CompressedFile.is(b)||ap.inputLimited||bp.inputLimited
                ||recording(a).conflicts(recording(b))||incompatibleCaptions(a,b)
                ||!sameVersion(ap,bp)||!captionNumbers(a.title).equals(captionNumbers(b.title)))return false;
        long delta=Math.abs(a.matchingDuration()-b.matchingDuration());
        if(Math.min(a.matchingDuration(),b.matchingDuration())<60000||delta>15000)return false;
        String x=clean(a.title),y=clean(b.title);
        if(x.contains("תקציר")!=y.contains("תקציר"))return false;
        if(x.equals(y)&&commonWords(a.artist,b.artist)>=2&&terms(a.artist).size()>=3)return true;
        if(delta>=5000)return false;
        if(commonWords(a.artist,b.artist)>=2&&x.contains("מחרוזת")&&y.contains("מחרוזת")
                &&delta<1500&&Math.min(a.matchingDuration(),b.matchingDuration())>480000)return true;
        if(delta<300&&commonWords(a.artist+" "+x,b.artist+" "+y)>=2
                &&commonWords(a.title,b.title)>0&&Math.min(a.matchingDuration(),b.matchingDuration())>600000)return true;
        if(!a.artist.equals(b.artist)||terms(a.artist).size()<2)return false;
        String u=loose(recording(a).title),v=loose(recording(b).title);
        if(delta<1500&&u.length()>=2&&v.length()>=2&&
                (u.contains(v)||v.contains(u)||commonWords(x,y)>=1&&x.contains("מקורי")!=y.contains("מקורי")))return true;
        return delta<=3000&&x.contains(clean(a.artist))&&y.contains(clean(b.artist))
                &&commonWords(x,y)>=2&&Math.abs(x.length()-y.length())>4;
    }
    // Preserve all-pairs checks. Accept disjoint partial credits only if
    // a full credit independently verifies both with sub-second agreement.
    static boolean literalAlias(Song incoming,MusicIdentity.Profile profile,Song conflict,List<Song> group){
        if(group.size()<2||CompressedFile.is(conflict)||incompatibleCaptions(incoming,conflict))return false;
        MusicIdentity.Profile otherProfile=CatalogAnalysis.profile(conflict);
        if(corroborated(incoming,profile,conflict,otherProfile)){
            for(Song witness:group){
                if(witness==conflict||witness==incoming)continue;
                MusicIdentity.Profile shared=CatalogAnalysis.profile(witness);
                if(compatible(incoming,profile,witness,shared)&&compatible(conflict,otherProfile,witness,shared))return true;
            }
        }
        if(clean(incoming.title).equals(clean(conflict.title))&&sameVersion(profile,CatalogAnalysis.profile(conflict))
                &&!recording(incoming).conflicts(recording(conflict))&&incoming.matchingDuration()>0&&conflict.matchingDuration()>0
                &&Math.abs(incoming.matchingDuration()-conflict.matchingDuration())<30000){
            for(Song full:group)if(full!=conflict&&closeAudio(incoming,full)&&full.artist.equals(conflict.artist)
                    &&commonWords(incoming.artist,full.title)>=2&&primary(full.title,full.artist).equals(clean(incoming.title)))return true;
        }
        if(closeAudio(incoming,conflict)&&incoming.artist.equals(conflict.artist)&&!incoming.artist.isEmpty()
                &&incoming.title.contains("סינגלים")&&!recording(incoming).conflicts(recording(conflict))){
            for(Song full:group)if(full!=conflict&&full.artist.equals(incoming.artist)
                    &&displayCore(incoming.title).replace(" ","").equals(displayCore(full.title).replace(" ",""))
                    &&closeAudio(incoming,full))return true;
        }
        if(closeAudio(incoming,conflict)&&!recording(incoming).conflicts(recording(conflict))
                &&editionNumbers(clean(incoming.title)).equals(editionNumbers(clean(conflict.title)))
                &&sameVersion(profile,CatalogAnalysis.profile(conflict))){
            for(Song witness:group)if(witness!=conflict&&closeAudio(incoming,witness)
                    &&commonWords(incoming.artist,witness.artist+" "+witness.title)>=1
                    &&commonWords(conflict.artist,witness.artist+" "+witness.title)>=1
                    &&compatible(incoming,profile,witness,CatalogAnalysis.profile(witness))
                    &&compatible(conflict,CatalogAnalysis.profile(conflict),witness,CatalogAnalysis.profile(witness))
                    &&(clean(witness.title).equals(clean(incoming.title))||clean(witness.title).equals(clean(conflict.title))
                    ||witness.title.contains("לזכר")||witness.title.contains("מגיש")))return true;
        }
        if(closeAudio(incoming,conflict)&&commonWords(incoming.title,conflict.title)>0
                &&editionNumbers(incoming.title).equals(editionNumbers(conflict.title))
                &&!recording(incoming).conflicts(recording(conflict))
                &&sameVersion(profile,CatalogAnalysis.profile(conflict))){
            for(Song full:group)if(full!=conflict&&full.artist.equals(conflict.artist)
                    &&embeddedCredit(full,incoming)&&closeAudio(full,incoming)
                    &&compatible(incoming,profile,full,CatalogAnalysis.profile(full)))return true;
        }
        // A complete credit line can confirm a shortened artist list. Only
        // use a witness when the conflicting row retains the same title.
        if(incoming.matchingDuration()>0&&conflict.matchingDuration()>0
                &&Math.abs(incoming.matchingDuration()-conflict.matchingDuration())<20000
                &&clean(incoming.title).equals(clean(conflict.title))&&clean(incoming.title).length()>=4
                &&(closeAudio(incoming,conflict)||commonWords(incoming.artist,conflict.artist)>0)
                &&!recording(incoming).conflicts(recording(conflict))&&sameVersion(profile,CatalogAnalysis.profile(conflict))){
            for(Song full:group)if(full!=conflict&&closeAudio(full,incoming)
                    &&commonWords(full.artist,incoming.artist)>0&&commonWords(full.artist,conflict.artist)>0
                    &&clean(full.title).equals(clean(conflict.title))&&compatible(incoming,profile,full,CatalogAnalysis.profile(full)))return true;
        }
        // A second feed can omit the ensemble from a medley listing.
        // Require an independently matched full listing with the identical title.
        if(conflict.title.startsWith("מחרוזת ")&&incoming.title.startsWith("מחרוזת ")
                &&!recording(incoming).conflicts(recording(conflict))&&sameVersion(profile,CatalogAnalysis.profile(conflict))){
            for(Song full:group)if(full!=conflict&&full.title.equals(conflict.title)&&closeAudio(full,conflict)
                    &&compatible(incoming,profile,full,CatalogAnalysis.profile(full)))return true;
        }
        if(closeAudio(incoming,conflict)
                &&Math.abs(incoming.matchingDuration()-conflict.matchingDuration())<=500&&!CompressedFile.is(incoming)
                &&!recording(incoming).conflicts(recording(conflict))
                &&sameVersion(profile,CatalogAnalysis.profile(conflict))){
            for(Song full:group)if(full!=conflict&&full.matchingDuration()>0
                    &&Math.abs(full.matchingDuration()-incoming.matchingDuration())<=500
                    &&Math.abs(full.matchingDuration()-conflict.matchingDuration())<=500
                    &&SingerCredits.corroborates(incoming,conflict,full)
                    &&compatible(incoming,profile,full,CatalogAnalysis.profile(full))
                    &&compatible(conflict,CatalogAnalysis.profile(conflict),full,CatalogAnalysis.profile(full)))return true;
        }
        // If two entries have identical title and full credit, a third
        // source can corroborate the label using the closer duration.
        for(Song full:group)if(full!=conflict&&full.artist.equals(conflict.artist)
                &&full.title.equals(conflict.title)&&closeAudio(full,incoming)
                &&Math.abs(full.matchingDuration()-incoming.matchingDuration())<=1000
                &&sameVersion(profile,CatalogAnalysis.profile(conflict))
                &&!recording(incoming).conflicts(recording(conflict))
                &&compatible(incoming,profile,full,CatalogAnalysis.profile(full)))return true;
        List<String> exact=UpdateQueue.exactKeys(conflict);
        if(exact.isEmpty())return false;
        for(Song alias:group){
            if(alias==conflict||!alias.artist.equals(incoming.artist)||!alias.title.equals(incoming.title))continue;
            if(!Collections.disjoint(exact,UpdateQueue.exactKeys(alias))
                    &&compatible(incoming,profile,alias,CatalogAnalysis.profile(alias)))return true;
        }
        return false;
    }
    private static boolean sameVersion(MusicIdentity.Profile a,MusicIdentity.Profile b){
        if(a.versions.equals(b.versions))return true;
        Set<String> x=new LinkedHashSet<>(a.versions),y=new LinkedHashSet<>(b.versions);
        x.remove("cover");y.remove("cover");
        return x.equals(y);
    }
    private static List<String> captionNumbers(String title){
        String text=title.replaceFirst("[.]\\d{3}$","").replaceFirst(" מתוך .+$","")
                .replaceFirst("^\\d{1,3} +","");
        String[] numbers={"zero","one","two","three","four","five","six","seven","eight","nine","ten"};
        text=MusicIdentity.normalize(text);
        for(int i=0;i<numbers.length;i++)if(text.startsWith(numbers[i]+" "))text=i+text.substring(numbers[i].length());
        return editionNumbers(text.replaceAll("(?<![a-z])(?:128|192|256|320) kbps",""));
    }
    // A channel's recurring video description is not a song title.
    private static final Pattern PROMO=Pattern.compile(
            "\\s*[|｜]\\s*(?=(?:קליפ|אנימציה|שיר |סרטון|וידאו|מילים ולחן|הקליפ הרשמי|האזינו |לצפייה |סינגל חדש|official |lyrics |music video|audio only).*)",Pattern.CASE_INSENSITIVE);
    private static String headlineRaw(String raw){
        String[] parts=PROMO.split(raw,2);
        return parts[0];
    }
    private static boolean separateHeadlines(Song a,Song b){
        if(!PROMO.matcher(a.title).find()||!PROMO.matcher(b.title).find())return false;
        String x=clean(headlineRaw(a.title)),y=clean(headlineRaw(b.title));
        if(x.isEmpty()||y.isEmpty()||loose(x).equals(loose(y)))return false;
        for(String word:x.split(" "))if(word.length()>=3&&(" "+y+" ").contains(" "+word+" "))return false;
        return true;
    }

    private static String shortCaption(String raw){
        String text=raw.replaceFirst("(?i)\\s*[-|]\\s*(?:מקורי|מחרוזת ריקודים|תקציר האלבום)$","")
                .replaceFirst("^(\\d+)\\s*[(][א-ת ]+[)]$","$1")
                .replaceFirst("(?i)\\s+(?:ווקאלי|וקאלי|live)(?:\\s*[(]קאבר[)])?$","")
                .replaceFirst("^(?:סט|מחרוזת) +","").replaceFirst(" +[.]?\\d{3}$","");
        return MusicIdentity.normalize(text).replaceAll("(.)\\1{2,}","$1");
    }
    private static boolean expanded(String small,String full){
        if(small.length()<3||!small.matches(".*[א-תa-z].*"))return false;
        String rest=(" "+full+" ").replace(" "+small+" "," ").trim();
        if(rest.equals(full)||rest.isEmpty())return false;
        return rest.matches("(?:[a-z ]+|.*(?:שירימ|מקהלת|מגיש|ביצוע|לזכר|סינגל|מחרוזת|אלבומ|קליפ|תקציר|זינג מיט).*)");
    }
    // Compare title words against the whole caption when feeds reverse fields
    // or put the performers on both sides of a dash.
    private static Set<String> terms(String text){
        Set<String> out=new LinkedHashSet<>();
        for(String word:clean(text).split(" ")){
            String key=word.replaceFirst("^ו(?=.{3})","").replaceAll("(.)\\1{2,}","$1");
            if(key.length()>=2&&!key.matches("מקהלת|מחרוזת|שירי|ניגונ|הופעה|מתוכ|קליפ|להקה|מגישימ|[0-9]+"))out.add(key);
        }
        return out;
    }
    private static boolean eventOverlap(Song a,Song b){
        Set<String> left=terms(a.title),right=terms(b.title);
        left.removeAll(terms(a.artist));right.removeAll(terms(b.artist));
        int matches=0;
        for(String word:left)for(String other:right){
            if(word.length()<4||other.length()<4)continue;
            if(word.equals(other)||word.matches("[מהלב]"+other)||other.matches("[מהלב]"+word)
                    ||word.matches("[מהלב].+")&&other.matches("[מהלב].+")&&word.substring(1).equals(other.substring(1))){
                if(++matches>=2)return true;
                break;
            }
        }
        return false;
    }
    private static int commonWords(String a,String b){
        Set<String> words=terms(a);
        words.retainAll(terms(b));
        return words.size();
    }
    private static boolean creditedTitle(Song a,Song b){
        Set<String> title=terms(a.title),other=terms(b.title);
        title.removeAll(terms(a.artist));
        if(title.isEmpty()||!other.containsAll(title))return false;
        Set<String> credit=terms(a.artist);
        credit.retainAll(terms(b.artist+" "+b.title));
        return credit.size()>=2&&(b.title.length()>a.title.length()+5||b.artist.contains(a.artist))
                &&(title.size()>1||title.iterator().next().length()>=4);
    }
    private static boolean sameProgramme(Song a,Song b){
        if(a.matchingDuration()<600000||b.matchingDuration()<600000||!nearDate(a,b)
                ||Math.abs(a.matchingDuration()-b.matchingDuration())>60000)return false;
        return clean(a.title).equals(clean(b.title))&&names(a.artist).size()>=5
                &&names(b.artist).size()>=5&&overlap(names(a.artist),names(b.artist))>=3;
    }
    private static boolean creditsOnly(Song song){
        Set<String> title=terms(song.title);
        return title.size()>=4&&terms(song.artist).containsAll(title);
    }
    private static final Pattern PART=Pattern.compile("(?:^|\\s)(?:חלק|מחרוזת|part)\\s+([א-ת]|[0-9]{1,3})(?=[ '״׳’.,|\\-]|$)",Pattern.CASE_INSENSITIVE);
    private static final Pattern QUALITY=Pattern.compile("(?i)\\s*[(\\[]?\\d{2,4}\\s*(?:kbps|kbit/s|p)[])]?\\s*$");
    private static String primary(String title,String artist){
        String raw=QUALITY.matcher(title).replaceFirst("");
        if(!raw.equals(title)&&raw.matches(".*[א-ת].*"))raw=raw.replaceFirst("(?i) +[a-z][a-z .'-]+$","");
        String[] parts=raw.split("\\s+[-–—|]\\s+");
        String text=clean(parts[parts.length-1]);
        String credit=clean(artist);
        if(!credit.isEmpty()&&text.startsWith(credit+" "))text=text.substring(credit.length()+1);
        return text.replaceFirst("^\\d{1,2} +","").replaceFirst("^סינגלימ +","")
                .replaceAll("(?i)(?<!\\S)(?:לייב|live|קריוקי|karaoke)(?!\\S)","").trim();
    }
    private static boolean differentSections(Song a,Song b){
        Matcher left=PART.matcher(a.title),right=PART.matcher(b.title);
        if(left.find()&&right.find()&&!left.group(1).equals(right.group(1)))return true;
        if(!a.artist.equals(b.artist)||a.artist.isEmpty())return false;
        boolean encoded=QUALITY.matcher(a.title).find()&&QUALITY.matcher(b.title).find();
        boolean credited=a.title.contains(" - ")&&b.title.contains(" - ")&&
                (a.title.contains(",")||b.title.contains(","));
        if(!encoded&&!credited)return false;
        String x=primary(a.title,a.artist),y=primary(b.title,b.artist);
        return x.length()>2&&y.length()>2&&!x.equals(y)&&commonWords(x,y)==0&&!loose(x).equals(loose(y));
    }
    private static boolean reversedCredits(Song a,Song b){
        return primary(a.title,a.artist).equals(clean(b.artist))&&terms(a.title).size()>=2
                &&commonWords(a.artist,b.title)>=2;
    }
    private static String coreWords(Song song){
        String title=clean(QUALITY.matcher(song.title).replaceFirst(""));
        String artist=clean(song.artist);
        if(!artist.isEmpty())title=(" "+title+" ").replace(" "+artist+" "," ");
        return title.replaceAll("(?<!\\S)(?:סינגלימ|מחרוזת|מיקס|live|לייב|שירי|[0-9]{1,2})(?!\\S)"," ")
                .replaceAll(" +"," ").trim();
    }
    private static String displayCore(String raw){
        String text=clean(QUALITY.matcher(raw).replaceFirst(""));
        if(text.matches(".*[א-ת].*"))text=text.replaceAll("[a-z]+"," ");
        return text.replaceFirst("^(?:סינגלימ|מחרוזת) +","").replaceAll(" +"," ").trim();
    }
    private static boolean longCaption(Song expanded,Song other,String y){
        String[] parts=expanded.title.split(" +[-–—|] +");
        return parts.length==2&&displayCore(parts[1]).equals(y)&&terms(y).size()>=2
                &&commonWords(parts[0],other.artist)>=2&&commonWords(parts[0],expanded.artist)>=1;
    }
    private static boolean descriptiveAlias(Song a,Song b,long delta,boolean recent){
        if(delta<=45000&&Math.min(a.matchingDuration(),b.matchingDuration())>600000&&a.date>0&&b.date>0&&Math.abs(a.date-b.date)<=10L*86400000
                &&(longCaption(a,b,displayCore(b.title))||longCaption(b,a,displayCore(a.title))))return true;
        if(recent&&delta<120000&&(reversedCredits(a,b)||reversedCredits(b,a))
                &&terms(a.title).size()>=2&&terms(b.title).size()>=2)return true;
        if(!recent&&delta>1500||delta>45000)return false;
        String x=displayCore(a.title),y=displayCore(b.title);
        if(x.length()<3||y.length()<3)return false;
        int shared=commonWords(a.artist,b.artist);
        if(recent&&shared>=2&&delta<5000&&terms(x).size()>=2&&terms(y).size()>=2
                &&(a.title.contains(" - ")&&x.startsWith(y+" ")||b.title.contains(" - ")&&y.startsWith(x+" "))
                &&editionNumbers(a.title).equals(editionNumbers(b.title)))return true;
        if(recent&&delta<250&&Math.min(a.matchingDuration(),b.matchingDuration())>600000
                &&shared>=1&&commonWords(x.replaceFirst("^סט +",""),y.replaceFirst("^סט +",""))>=1&&terms(x).size()>=2&&terms(y).size()>=2
                &&!weakName(clean(a.artist)).isEmpty()&&weakName(clean(a.artist)).equals(weakName(clean(b.artist)))
                &&editionNumbers(a.title).equals(editionNumbers(b.title)))return true;
        if(delta<1500&&recent&&a.artist.equals(b.artist)&&terms(a.artist).size()>=2
                &&(x.equals(clean(a.artist))||y.equals(clean(b.artist))))return true;
        if(delta<1500&&recent&&shared>=1&&x.equals(y)&&x.length()>=4)return true;
        if(delta<1500&&recent&&loose(x).equals(loose(y))&&terms(x).size()>=2
                &&weakName(clean(a.artist)).length()>0&&weakName(clean(b.artist)).length()>0){
            String[] left=clean(a.artist).split(" "),right=clean(b.artist).split(" ");
            String first=left[0].replaceAll("[יו]",""),second=right[0].replaceAll("[יו]","");
            if(weakName(clean(a.artist)).split(" ")[1].equals(weakName(clean(b.artist)).split(" ")[1])&&(left[0].charAt(0)==right[0].charAt(0)
                    ||delta<500&&Math.min(first.length(),second.length())>=2
                    &&(first.endsWith(second)||second.endsWith(first))))return true;
        }
        if(delta<1500&&recent&&commonWords(a.artist,b.title)>=2&&clean(b.artist).equals(x))return true;
        if(delta<1500&&recent&&commonWords(b.artist,a.title)>=2&&clean(a.artist).equals(y))return true;
        if(!recent)return false;
        if(delta<6000&&shared>=2&&(a.title.contains("|")||b.title.contains("|"))){
            if(terms(x).equals(terms(y))&&terms(x).size()>=3)return true;
            if((x.startsWith(y+" ")||y.startsWith(x+" "))&&(a.title.endsWith("#")||b.title.endsWith("#")))return true;
        }
        if(delta<15000&&shared>=1&&terms(x).size()>=2&&x.equals(y))return true;
        return delta<45000&&Math.min(a.matchingDuration(),b.matchingDuration())>600000
                &&terms(x).size()>=2&&(x.equals(y)||x.endsWith(" "+y)||y.endsWith(" "+x))
                &&shared>=1&&commonWords(a.artist+" "+x,b.artist+" "+y)>=3;
    }
    private static boolean listEvidence(Song a,Song b,boolean recent,long delta){
        if(a.artist.isEmpty()||b.artist.isEmpty())return false;
        String x=coreWords(a),y=coreWords(b);
        if(descriptiveAlias(a,b,delta,recent))return true;
        if(a.artist.equals(b.artist)&&delta<3000&&terms(x).size()>=4&&
                (x.replace(" ר "," רבי ").startsWith(y.replace(" ר "," רבי ")+" ")||
                y.replace(" ר "," רבי ").startsWith(x.replace(" ר "," רבי ")+" "))&&commonWords(x,y)>=4)return true;
        if(!editionNumbers(a.title).equals(editionNumbers(b.title))
                &&!a.title.contains("מיקס-")&&!b.title.contains("מיקס-"))return false;
        if(delta<2500&&a.artist.equals(b.artist)&&x.length()>=5&&x.equals(y))return true;
        if(delta<1000&&x.length()>=3&&y.length()>=3
                &&(clean(a.title).equals(clean(b.artist))&&clean(a.artist).endsWith(" "+y)
                ||clean(b.title).equals(clean(a.artist))&&clean(b.artist).endsWith(" "+x)))return true;
        if(delta<1000&&x.length()>=4&&x.equals(y)&&commonWords(a.artist,b.artist)>=1
                &&(a.artist.startsWith(b.artist)||b.artist.startsWith(a.artist)))return true;
        if(!recent)return false;
        if(delta<1500&&a.artist.equals(b.artist)&&x.length()>=4&&
                x.replaceAll(" ה$"," השמ").replaceAll("א ","ה ").equals(y.replaceAll(" ה$"," השמ").replaceAll("א ","ה ")))return true;
        if(delta<1500&&x.length()>=4&&x.equals(y)&&commonWords(a.artist,b.artist)>=1)return true;
        if(delta<1500&&x.equals(y)&&x.matches("[a-z ]{12,}")&&terms(x).size()>=3)return true;
        return delta<=45000&&Math.min(a.matchingDuration(),b.matchingDuration())>600000
                &&commonWords(a.artist+" "+a.title,b.artist+" "+b.title)>=3
                &&commonWords(a.title,b.title)>=2&&editionNumbers(a.title).equals(editionNumbers(b.title));
    }
    private static boolean listingMatch(Song a,Song b,long delta,boolean recent){
        if(delta>9500&&!recent)return false;
        if(delta<1000&&recent&&commonWords(a.artist,b.artist)>0&&clean(a.title).equals(clean(b.title))
                &&clean(a.title).length()>=4)return true;
        if(recent&&delta<=5000&&editionNumbers(a.title).equals(editionNumbers(b.title))&&commonWords(a.artist,b.artist)>=3
                &&terms(a.title).size()>=2&&terms(a.title).equals(terms(b.title)))return true;
        if((a.title.contains(" - ")||a.title.contains(" | "))&&(b.title.contains(" - ")||b.title.contains(" | "))
                &&!clean(a.title).equals(clean(b.title)))return false;
        String x=primary(a.title,a.artist),y=primary(b.title,b.artist);
        if(x.length()<3||y.length()<3)return false;
        if(delta<1500&&(reversedCredits(a,b)||reversedCredits(b,a)))return true;
        if(delta<1500&&x.equals(y)&&x.length()>=5&&commonWords(a.artist,b.artist+" "+b.title)>=1&&commonWords(b.artist,a.artist+" "+a.title)>=1
                &&(a.title.contains(" - ")||b.title.contains(" - ")))return true;
        if(a.artist.equals(b.artist)&&!names(a.artist).isEmpty()&&delta<1500){
            if(QUALITY.matcher(a.title).find()&&QUALITY.matcher(b.title).find()
                    &&clean(a.title).equals(clean(b.title)))return true;
            if(x.replace(" ","").equals(y.replace(" ","")))return true;
            if(delta<250&&((x+" 1").equals(y)||(y+" 1").equals(x)))return true;
        }
        if(delta<1500&&recent&&a.artist.equals(b.artist)&&!names(a.artist).isEmpty()
                &&x.replaceAll(" ה$"," השמ").equals(y.replaceAll(" ה$"," השמ")))return true;
        if(!recent||!x.equals(y))return false;
        int common=commonWords(a.artist,b.artist);
        return common>=2||common>=1&&delta<2000&&x.length()>=5;
    }
    private static boolean incompatibleCaptions(Song a,Song b){
        if(differentSections(a,b)||separateHeadlines(a,b)||SingerCredits.conflictingSeries(a.title,b.title))return true;
        if(a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())>60000
                &&a.artist.contains("מקהלת ")&&b.artist.contains("מקהלת ")
                &&!clean(a.artist.substring(a.artist.lastIndexOf("מקהלת "))).equals(clean(b.artist.substring(b.artist.lastIndexOf("מקהלת "))))
                &&!recentRelease(a,b,false))return true;
        if(a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())>60000
                &&(a.title.contains("בלייב")!=b.title.contains("בלייב")))return true;
        if(!a.artist.equals(b.artist)&&a.title.contains(" - ")!=b.title.contains(" - ")){
            Song expanded=a.title.contains(" - ")?a:b;
            Song plain=expanded==a?b:a;
            String names=expanded.title.substring(0,expanded.title.indexOf(" - "));
            if(names.contains(" & ")&&terms(names).size()>=4&&terms(plain.artist).size()>=2
                    &&commonWords(names,plain.artist)==0&&commonWords(plain.artist,expanded.artist)==0
                    &&commonWords(plain.title,expanded.title)>=2)return true;
        }
        if(a.title.contains("מחדשים את")!=b.title.contains("מחדשים את")
                &&a.artist.equals(b.artist)&&commonWords(a.title,b.title)==0)return true;
        if(a.title.startsWith("חלק ")&&b.title.startsWith("חלק ")&&a.title.matches("חלק [א-ת0-9]+")
                &&b.title.matches("חלק [א-ת0-9]+")&&!a.title.equals(b.title))return true;
        if(a.matchingDuration()<=0||b.matchingDuration()<=0)return false;
        long diff=Math.abs(a.matchingDuration()-b.matchingDuration());
        if(diff>2000&&a.title.length()>24&&b.title.length()>24&&creditsOnly(a)&&creditsOnly(b))return true;
        if(diff>2000&&(a.title.startsWith("מחרוזת ")||b.title.startsWith("מחרוזת "))
                &&(a.title.contains(" - ")||b.title.contains(" - "))&&commonWords(a.artist,b.artist)<2
                &&(RecordingText.filename(a.title).endsWith(b.title)||RecordingText.filename(b.title).endsWith(a.title)))return true;
        return false;
    }
    private static boolean expandedCredits(Song a,Song b){
        String title=clean(a.title);
        return title.length()>=4&&(" "+clean(b.title)+" ").contains(" "+title+" ")
                &&commonWords(a.artist,b.title+" "+b.artist)>=1
                &&(commonWords(a.artist,b.title)>=2||commonWords(a.artist,b.artist)>=1&&b.title.contains("מקהלת"));
    }
    private static final Pattern SERIES_CREDIT=Pattern.compile(
            "(?iu) +[-–—|] +(?:זינג מיט|שירו עם|שרים עם|שרים יחד עם|sing along with|sing-along with) +");
    private static boolean labelledSeries(String x,String y){
        return x.startsWith(y+" ")&&y.length()>=4&&x.substring(y.length()).trim().matches("[a-z ]+([0-9]+)?");
    }
    // A short listing may give only the opening word of the refrain.
    // Source upload dates can be years apart even for the same audio.
    private static boolean liveRefrain(Song live,Song plain){
        String label=live.title.replaceFirst("(?i) +[-–—|] +(?:לייב|live)$","");
        if(label.equals(live.title)||!live.artist.equals(plain.artist)||names(live.artist).isEmpty())return false;
        String word=clean(label).replaceFirst("^ה(?=[א-ת]{4,}$)","");
        String other=clean(plain.title);
        return word.matches("[א-ת]{4,}")&&(other.equals(word)||other.equals("ה"+word)
                ||other.startsWith(clean(plain.artist)+" ")&&other.endsWith(" "+word));
    }
    private static boolean shortRefrain(String title,String extended){
        return title.matches("[א-ת]{5,}")&&extended.startsWith(title+" ")
                &&extended.substring(title.length()+1).matches("[א-ת]{4,}");
    }
    private static boolean detailedCaption(Song a,Song b,String x,String y,int shared,long delta,boolean recent){
        if(delta<3000&&shared>0&&a.artist.equals(b.artist)&&a.catalogSize()>0&&b.catalogSize()>0
                &&Math.abs(a.catalogSize()-b.catalogSize())<Math.max(a.catalogSize(),b.catalogSize())/50
                &&(shortRefrain(x,y)||shortRefrain(y,x)))return true;
        if(delta<3500&&shared==0&&commonWords(a.title,b.title)>0
                &&(embeddedCredit(a,b)||embeddedCredit(b,a)))return true;
        if(delta>=1500)return false;
        if(crowdCaption(a,b)||crowdCaption(b,a))return true;
        if(delta<500&&(revivalCredit(a,b)||revivalCredit(b,a)))return true;
        if(shared==0&&!a.source.equals(b.source)&&a.matchingDuration()>60000&&x.matches("[א-ת ]{5,}")&&x.equals(y)&&x.length()>=5&&delta<500&&a.catalogSize()>0&&b.catalogSize()>0
                &&Math.abs(a.catalogSize()-b.catalogSize())<Math.max(a.catalogSize(),b.catalogSize())/100
                &&(recent||delta<50))return true;
        if(shared>=2&&delta<1000&&(x.matches(".*[א-ת].*[a-z].*")||y.matches(".*[א-ת].*[a-z].*"))
                &&(x+" ").replaceAll("([0-9]+) ([a-z ]+)\\1 $","$1 $2").trim().equals(
                (y+" ").replaceAll("([0-9]+) ([a-z ]+)\\1 $","$1 $2").trim()))return true;
        if(shared>=1&&recent&&(labelledSeries(x,y)||labelledSeries(y,x)))return true;
        if(shared>0&&delta<500&&(a.title.contains("מגיש")||b.title.contains("מגיש"))
                &&(clean(a.title).contains(clean(b.title))||clean(b.title).contains(clean(a.title))))return true;
        if((shared>0||commonWords(a.artist,b.artist)>=2)&&delta<1200&&(a.title.contains(" שירים ")||b.title.contains(" שירים "))
                &&x.split(" ")[0].equals(y.split(" ")[0])&&x.split(" ")[0].length()>=5
                &&(x.endsWith(" 1")||y.endsWith(" 1")))return true;
        if(delta<1000&&!a.artist.equals(b.artist)&&(a.title.contains("מחרוזת")||b.title.contains("מחרוזת"))
                &&(a.title.contains("מגיש")||b.title.contains("מגיש")||a.title.contains("במחרוזת")||b.title.contains("במחרוזת"))
                && (editionNumbers(x).equals(editionNumbers(y))||a.title.matches(".*[.]\\d{3}$")||b.title.matches(".*[.]\\d{3}$"))
                &&commonWords(a.artist+" "+a.title,b.artist+" "+b.title)>=3
                &&(a.title.contains("שירי")||b.title.contains("שירי")))return true;
        if(delta<1000&&commonWords(a.artist+" "+a.title,b.artist+" "+b.title)>=4
                &&(a.title.contains("מקהלת")||b.title.contains("מקהלת"))
                &&commonWords(a.title,b.title)>=2&&editionNumbers(x).equals(editionNumbers(y)))return true;
        if(delta<500&&commonWords(a.artist+" "+a.title,b.artist+" "+b.title)>=4
                &&(expandedCredits(a,b)||expandedCredits(b,a)))return true;
        return false;
    }
    private static boolean sameDayRecording(Song a,Song b,Set<String> versions){
        if(a.date<=0||a.date/86400000!=b.date/86400000||!recentRelease(a,b,true)
                ||"archive-month".equals(a.dateKind)||"archive-month".equals(b.dateKind)
                ||Math.min(a.matchingDuration(),b.matchingDuration())<30000||Math.abs(a.matchingDuration()-b.matchingDuration())>=1000
                ||!clean(a.artist).equals(clean(b.artist))||names(a.artist).isEmpty())return false;
        if(versions.contains("remix")||versions.contains("mashup"))return false;
        String x=shortCaption(headlineRaw(a.title)),y=shortCaption(headlineRaw(b.title));
        if(versions.contains("karaoke")){
            x=x.replaceAll("(?<!\\S)(?:פלייבק|קריוקי|karaoke)(?!\\S)","").trim();
            y=y.replaceAll("(?<!\\S)(?:פלייבק|קריוקי|karaoke)(?!\\S)","").trim();
        }
        if(x.contains("תקציר")!=y.contains("תקציר")||differentSections(a,b))return false;
        if(x.isEmpty()||y.isEmpty()||!editionNumbers(x).equals(editionNumbers(y)))return false;
        if(x.equals(y))return true;
        return a.matchingDuration()==b.matchingDuration()&&a.catalogSize()>0&&b.catalogSize()>0
                &&Math.abs(a.catalogSize()-b.catalogSize())<Math.max(a.catalogSize(),b.catalogSize())/100
                &&x.endsWith(clean(a.artist))&&y.endsWith(clean(a.artist));
    }
    private static boolean embeddedCredit(Song description,Song single){
        Set<String> artist=terms(single.artist);
        if(artist.size()<2||!terms(description.title).containsAll(artist))return false;
        String first=clean(single.title).split(" ")[0];
        return first.length()>=4&&clean(description.title).endsWith(" "+first);
    }
    private static boolean revivalCredit(Song caption,Song track){
        int action=caption.title.indexOf("מחדשים את");
        if(action<0)return false;
        String performers=caption.title.substring(0,action);
        return terms(track.artist).size()>=3&&terms(performers).containsAll(terms(track.artist));
    }
    private static boolean crowdCaption(Song shortRow,Song longRow){
        String name=clean(shortRow.title.split(" [-–—|] ",2)[0]);
        return name.length()>=3&&longRow.title.contains("שירת המונים")
                &&clean(longRow.title).endsWith(" "+name)
                &&commonWords(shortRow.artist,longRow.title+" "+longRow.artist)>=3;
    }
    // A location or a venue shared by two headlines is not a credit.
    // Look for an actual performer from one record in the opposite caption.
    private static boolean linksCredits(Song a,Song b){
        return commonWords(a.artist,b.title)>0||commonWords(b.artist,a.title)>0;
    }
    private static boolean captionMatch(Song a,Song b,MusicIdentity.Profile ap,MusicIdentity.Profile bp,boolean recent){
        List<String> left=names(a.artist),right=names(b.artist);
        int shared=overlap(left,right);
        long delta=Math.abs(a.matchingDuration()-b.matchingDuration());
        if(delta<6500&&sameVersion(ap,bp)&&!a.artist.equals(b.artist)
                &&(a.title.contains("מקהלת")||b.title.contains("מקהלת")||a.title.contains(" ו")||b.title.contains(" ו"))
                &&commonWords(a.artist+" "+a.title,b.artist+" "+b.title)>=2
                &&linksCredits(a,b)
                &&(a.title.contains("מקהלת")||b.title.contains("מקהלת")||commonWords(a.title,b.artist)+commonWords(b.title,a.artist)>=2)
                &&commonWords(a.title,b.title)>=1){
            for(String word:terms(a.title))if(word.length()>=6&&terms(b.title).contains(word)
                    &&!terms(a.artist+" "+b.artist).contains(word)&&!word.matches("ריקודימ|הגדולימ|אלבומימ")
                    &&captionNumbers(a.title).equals(captionNumbers(b.title)))return true;
        }
        if(delta<5000&&ap.versions.size()+bp.versions.size()==1
                &&(ap.versions.contains("live")&&liveRefrain(a,b)||bp.versions.contains("live")&&liveRefrain(b,a)))return true;
        if(shared>0&&delta<3000&&(ap.versions.contains("live")!=bp.versions.contains("live"))
                &&(a.title.contains("(לייב)")||b.title.contains("(לייב)"))
                &&(a.title.startsWith(b.title+" (לייב)")||b.title.startsWith(a.title+" (לייב)"))
                &&ap.versions.size()+bp.versions.size()==1)return true;
        if(shared==0&&delta<5000&&recent&&Math.min(a.matchingDuration(),b.matchingDuration())>600000
                &&sameVersion(ap,bp)&&commonWords(a.artist,b.artist)>0
                &&shortCaption(a.title).split(" ")[0].equals(shortCaption(b.title).split(" ")[0])
                &&shortCaption(a.title).split(" ")[0].length()>=4)return true;
        if(shared==0&&delta>=1500&&!recent)return false;
        Set<String> versions=new LinkedHashSet<>(ap.versions);
        versions.addAll(bp.versions);
        if(sameVersion(ap,bp)&&listingMatch(a,b,delta,recent))return true;
        if(sameDayRecording(a,b,versions))return true;
        versions.remove("cover");versions.remove("live");versions.remove("a_cappella");
        if(!versions.isEmpty()&&!sameVersion(ap,bp))return false;
        if(!recent&&!sameVersion(ap,bp)&&!(delta<1500&&a.artist.equals(b.artist)&&versions.isEmpty()))return false;
        if(a.title.contains("תקציר")!=b.title.contains("תקציר")&&(!recent||delta>1000||a.matchingDuration()<600000))return false;
        String x=shortCaption(headlineRaw(a.title)),y=shortCaption(headlineRaw(b.title));
        if(x.isEmpty()||y.isEmpty())return false;
        if(detailedCaption(a,b,x,y,shared,delta,recent))return true;
        if(shared>0&&shared<Math.min(left.size(),right.size())&&!recent&&shared<3
                &&!(delta<500&&terms(a.artist).size()>=3&&terms(b.artist).size()>=3
                &&commonWords(a.artist,b.artist)>=3))return false;
        if(delta<1500&&editionNumbers(x).equals(editionNumbers(y))){
            if(creditedTitle(a,b)||creditedTitle(b,a))return true;
            if(shared==0&&commonWords(a.title,b.artist)>=2&&commonWords(b.title,a.artist)>=2
                    &&commonWords(a.title,b.artist)+commonWords(b.title,a.artist)>=5)return true;
        }
        if(shared==0)return false;
        if(x.equals(y))return recent||delta<2000||shared>=2;
        if(delta<1200&&recent&&x.replace(" ","").equals(y.replace(" ","")))return true;
        if(delta<1200&&shared>=1&&
                (x.startsWith(y+" ")||y.startsWith(x+" "))&&
                (SERIES_CREDIT.matcher(a.title).find()||SERIES_CREDIT.matcher(b.title).find()))return true;
        if(delta<1200&&shared>=1&&Math.min(a.matchingDuration(),b.matchingDuration())>600000&&recent
                &&(x.startsWith(y+" ")||y.startsWith(x+" "))&&Math.min(x.length(),y.length())>=5)return true;
        if(delta<1200&&(a.title.contains("לזכר")!=b.title.contains("לזכר"))
                &&eventOverlap(a,b))return true;
        if(delta>=2000&&!recent)return false;
        if(shared>=3&&recent&&delta<1000&&x.matches("חלק [א-ת]")!=y.matches("חלק [א-ת]"))return true;
        if(!editionNumbers(x).equals(editionNumbers(y)))return false;
        return expanded(x,y)||expanded(y,x);
    }
    // A series can contain hundreds of otherwise identical captions. Compare
    // explicit terminal part numbers before doing fuzzy credit analysis.
    private static boolean numberedSeries(String a,String b){
        int i=a.lastIndexOf(' ');
        if(i<1||i!=b.lastIndexOf(' ')||!a.regionMatches(0,b,0,i)||a.equals(b))return false;
        int x=partNumber(a,i+1),y=partNumber(b,i+1);
        return x>=0&&y>=0&&x!=y;
    }
    private static int partNumber(String text,int start){
        if(start==text.length()||text.length()-start>2)return -1;
        int n=0;
        for(int i=start;i<text.length();i++){
            int digit=text.charAt(i)-'0';
            if(digit<0||digit>9)return -1;
            n=n*10+digit;
        }
        return n;
    }
    // Tight timing can corroborate incomplete provider labels without ever
    // treating an absent publication date as today's date.
    private static boolean preciseCredit(Song a,Song b,long delta,boolean version){
        if(delta>1500||a.artist.isEmpty()||b.artist.isEmpty())return false;
        String left=clean(a.artist),right=clean(b.artist);
        boolean same=left.equals(right)&&left.length()>=5;
        String x=clean(a.title),y=clean(b.title);
        if(x.contains("תקציר")!=y.contains("תקציר")||x.contains("טעימה")!=y.contains("טעימה"))return false;
        boolean sameNumber=captionNumbers(a.title).equals(captionNumbers(b.title));
        if((same||commonWords(left,right)>=2)&&version&&delta<100&&Math.min(a.matchingDuration(),b.matchingDuration())>480000
                &&(x.equals("מחרוזת")&&y.startsWith(x+" ")||y.equals("מחרוזת")&&x.startsWith(y+" ")))return true;
        if(!sameNumber)return false;
        if(!version){
            return same&&delta<100&&commonWords(x,y)>=4&&commonWords(x,right)>=1;
        }
        if(a.size>0&&a.size==b.size&&delta<500){
            if(x.equals(y)&&terms(x).size()>=3&&x.length()>=8&&Math.min(a.matchingDuration(),b.matchingDuration())>=60000
                    &&SingerCredits.ensemble(a.artist)!=SingerCredits.ensemble(b.artist))return true;
            if(same&&(x.endsWith(" ה"+y)||y.endsWith(" ה"+x)))return true;
        }
        if(delta<300&&commonWords(left,right)>0&&a.size>0&&b.size>0
                &&Math.abs(a.size-b.size)<Math.max(a.size,b.size)/100){
            if(terms(x).size()>=3&&terms(y).size()>=3&&(x.startsWith(y+" ")||y.startsWith(x+" ")))return true;
            if(same&&delta==0&&Math.abs(a.size-b.size)<16&&commonWords(x,y)>=1
                    &&x.endsWith(left)&&y.endsWith(left))return true;
        }
        if(delta<=1000&&same){
            String small=x.length()<y.length()?x:y;
            String large=x.length()<y.length()?y:x;
            for(String word:terms(small))if(word.length()>=4&&!terms(left).contains(word)
                    &&(" "+large+" ").contains(" "+word+" ")&&small.startsWith(word+" "+word))return true;
        }
        if(!same)return false;
        if(delta<200&&Math.min(a.matchingDuration(),b.matchingDuration())>120000){
            if(commonWords(x,y)>=4&&x.contains(left)&&y.contains(right)
                    &&!a.title.contains(" - ")&&!b.title.contains(" - ")
                    &&!x.contains("http")&&!y.contains("http")&&!a.title.contains(".")&&!b.title.contains("."))return true;
            String[] u=x.split(" "),v=y.split(" ");
            if(u.length==2&&v.length==2&&Math.min(u[0].length(),v[0].length())<=2
                    &&u[1].length()>=4&&loose(u[1]).equals(loose(v[1])))return true;
        }
        String shortTitle=x.length()<y.length()?x:y,full=x.length()<y.length()?y:x;
        return shortTitle.length()>=4&&shortTitle.split(" ").length==1&&(a.title.contains(" - ")||b.title.contains(" - "))
                &&(" "+full+" ").contains(" "+shortTitle+" ");
    }
    // Normalize for comparison only. Preserve meaningful decimals and episode numbers.
    private static final Pattern INTEGER_EDITION=Pattern.compile("(?<![\\d.])(\\d+)\\.0+(?![\\d.])");
    private static final Pattern SHORT_NAME=Pattern.compile("(?<![א-ת])ה['׳’](?![א-ת])");
    private static final Pattern OPTIONAL_LETTERS=Pattern.compile("[יועא]");
    private static String caption(String raw){
        String expanded=SHORT_NAME.matcher(raw).replaceAll("השם");
        return MusicIdentity.normalize(INTEGER_EDITION.matcher(expanded).replaceAll("$1"));
    }
    static String consonants(String text){
        return OPTIONAL_LETTERS.matcher(text).replaceAll("");
    }
    private static boolean sameCredit(String x,String y){
        if(x.isEmpty()||y.isEmpty())return false;
        if(x.equals(y))return true;
        String a=consonants(x),b=consonants(y);
        return a.replace(" ","").length()>=3&&a.equals(b);
    }
    private static boolean containsCredit(String full,String part){
        if(part.length()<4||!part.contains(" "))return false;
        return (" "+full+" ").contains(" "+part+" ")
                ||consonants(part).replace(" ","").length()>=4
                &&(" "+consonants(full)+" ").contains(" "+consonants(part)+" ");
    }
    private static boolean expandedMatch(Song a,MusicIdentity.Profile ap,Song b,MusicIdentity.Profile bp){
        long da=a.matchingDuration(),db=b.matchingDuration(),delta=Math.abs(da-db);
        if(da<=0||db<=0||delta>60000||!ap.versions.equals(bp.versions)
                ||performance(a.title)!=performance(b.title)||!ap.meaningfulArtist||!bp.meaningfulArtist)return false;
        String x=caption(RecordingText.withoutAudioExtension(a.title)),y=caption(RecordingText.withoutAudioExtension(b.title));
        if(x.contains("תקציר")!=y.contains("תקציר")||differentSections(a,b))return false;
        if(x.isEmpty()||y.isEmpty()||!editionNumbers(x).equals(editionNumbers(y)))return false;
        String p=caption(a.artist),q=caption(b.artist);
        if(p.isEmpty()||q.isEmpty())return false;
        boolean credit=sameCredit(p,q);
        boolean dated=nearDate(a,b)&&Math.abs(a.date-b.date)<=3L*86400000;
        boolean size=a.size>0&&b.size>0&&Math.abs(a.size-b.size)<=Math.max(a.size,b.size)/20;
        if(delta>10000)return credit&&x.equals(y)&&dated&&(size||x.length()>=6)
                &&delta<=Math.min(da,db)/3;
        if(x.equals(y)&&credit)return true;
        boolean supported=dated||size||delta<=1500;
        if(!credit&&!((containsCredit(p,q)||containsCredit(q,p))&&supported)
                &&!MusicIdentity.crossScript(p,q))return false;
        if(x.equals(y))return true;
        if(MusicIdentity.crossScript(x,y))return credit||supported;
        if(x.startsWith(y+" ")||y.startsWith(x+" "))
            return credit&&(dated||size&&delta<=1500);
        if(!credit)return false;
        if(MusicIdentity.lightTitleChanges(x,y))return true;
        return p.equals(q)&&(dated||size)&&delta<=5000
                &&MusicIdentity.nearTitleWords(java.util.Arrays.asList(x.split(" ")),java.util.Arrays.asList(y.split(" ")));
    }
    // Anonymous entries from a single feed often differ only by a serial.
    // Never use this shortcut to discard recording, timing or file evidence.
    static boolean distinctSerials(Song a,Song b){
        if(!a.artist.isEmpty()||!b.artist.isEmpty()||!a.source.equals(b.source)
                ||a.size>0||b.size>0||a.matchingDuration()>0||b.matchingDuration()>0
                ||a.fileEvidence!=null||b.fileEvidence!=null||!a.md5.isEmpty()||!b.md5.isEmpty()
                ||!a.observedMd5.isEmpty()||!b.observedMd5.isEmpty())return false;
        int split=a.title.lastIndexOf('-');
        if(split<1||split!=b.title.lastIndexOf('-')||!a.title.regionMatches(0,b.title,0,split))return false;
        int x=serialNumber(a.title,split+1),y=serialNumber(b.title,split+1);
        return x>=0&&y>=0&&x!=y;
    }
    private static int serialNumber(String text,int from){
        if(from>=text.length()||text.length()-from>9)return -1;
        int value=0;
        for(int i=from;i<text.length();i++){
            int digit=text.charAt(i)-'0';
            if(digit<0||digit>9)return -1;
            value=10*value+digit;
        }
        return value;
    }
    static boolean compatible(Song a,MusicIdentity.Profile ap,Song b,MusicIdentity.Profile bp){
        return compatible(a,ap,b,bp,null,null);
    }
    static boolean compatible(Song a,MusicIdentity.Profile ap,Song b,MusicIdentity.Profile bp,Recording first,Recording second){
        if(distinctSerials(a,b)||a.artist.equals(b.artist)&&numberedSeries(a.title,b.title))return false;
        if(CompressedFile.is(a)||CompressedFile.is(b)||ap==null||bp==null||ap.inputLimited||bp.inputLimited)return false;
        Recording x=first==null?recording(a):first,y=second==null?recording(b):second;
        if(x.conflicts(y))return false;
        if(expandedMatch(a,ap,b,bp))return true;
        if(incompatibleCaptions(a,b))return false;
        boolean close=closeAudio(a,b),dated=nearDate(a,b);
        if(close && ap.meaningfulArtist && bp.meaningfulArtist && ap.meaningfulTitle && bp.meaningfulTitle
                && ap.versions.equals(bp.versions) && performance(a.title)==performance(b.title)
                && (creditedTitle(x,y) || !clean(a.title).isEmpty() && clean(a.title).equals(clean(b.title)))
                && !clean(a.artist).isEmpty() && clean(a.artist).equals(clean(b.artist)))return true;
        boolean similarTime=a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<10000;
        boolean recent=recentRelease(a,b,similarTime);
        if(similarTime&&!recent&&a.artist.equals(b.artist)&&a.title.contains(" - ")!=b.title.contains(" - ")){
            Song expanded=a.title.contains(" - ")?a:b;
            Song other=expanded==a?b:a;
            String[] parts=expanded.title.split(" - ",2);
            if(parts.length==2&&parts[0].contains(" & ")&&terms(parts[0]).size()>=4
                    &&commonWords(parts[0],a.artist)>=1&&terms(parts[1]).size()==1
                    &&commonWords(parts[1],other.title)==0&&Math.abs(a.matchingDuration()-b.matchingDuration())>1500)return false;
        }
        boolean liveOnly=(ap.versions.isEmpty()&&bp.versions.equals(Collections.singleton("live")))
                ||(bp.versions.isEmpty()&&ap.versions.equals(Collections.singleton("live")));
        if(similarTime&&(sameVersion(ap,bp)||liveOnly)&&preciseCredit(a,b,
                Math.abs(a.matchingDuration()-b.matchingDuration()),!liveOnly))return true;
        if(sameVersion(ap,bp)&&(recent||similarTime)
                &&SingerCredits.supported(a,b,recent,Math.min(a.matchingDuration(),b.matchingDuration())<=0
                        ?Long.MAX_VALUE:Math.abs(a.matchingDuration()-b.matchingDuration()),
                        captionNumbers(a.title).equals(captionNumbers(b.title))))return true;
        if(similarTime&&a.title.matches("חלק [א-ת]")!=b.title.matches("חלק [א-ת]")&&recent&&close
                &&(creditsOnly(a)||creditsOnly(b))&&overlap(names(a.artist),names(b.artist))>=3&&sameVersion(ap,bp))return true;
        if((similarTime||recent||nearDate(a,b)||Math.min(a.matchingDuration(),b.matchingDuration())>600000)&&sameVersion(ap,bp)&&a.matchingDuration()>0&&b.matchingDuration()>0
                &&listEvidence(a,b,recent,Math.abs(a.matchingDuration()-b.matchingDuration())))return true;
        if(!similarTime&&sameVersion(ap,bp)&&sameProgramme(a,b))return true;
        if(similarTime&&captionMatch(a,b,ap,bp,recent))return true;
        boolean version=sameVersion(ap,bp);
        if(version&&!similarTime&&a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<=15000
                &&SingerCredits.repeatedCredit(a,b)&&editionNumbers(x.title).equals(editionNumbers(y.title)))return true;
        Set<String> specified=ap.versions.isEmpty()?bp.versions:ap.versions;
        if(!version&&(ap.versions.isEmpty()||bp.versions.isEmpty())&&similarTime&&recent&&specified.equals(Collections.singleton("remix"))
                &&a.title.contains("רמיקס")&&b.title.contains("רמיקס"))version=true;
        if(!version&&ap.versions.contains("remix")&&bp.versions.contains("remix")
                &&similarTime&&recent){
            Set<String> all=new LinkedHashSet<>(ap.versions);all.addAll(bp.versions);
            version=all.size()==2&&all.contains("mashup");
        }
        boolean omitted=(ap.versions.isEmpty()||bp.versions.isEmpty())&&specified.size()==1
                &&(specified.contains("a_cappella")||specified.contains("live"));
        boolean suffixOnly=similarTime&&Math.abs(a.matchingDuration()-b.matchingDuration())<1000
                &&(editionNumbers(x.title).isEmpty()!=editionNumbers(y.title).isEmpty())
                &&(recent&&(a.title.matches(".*#[0-9]+$")||b.title.matches(".*#[0-9]+$")
                ||a.title.endsWith("..")||b.title.endsWith("..")||x.title.equals("מחרוזת")||y.title.equals("מחרוזת"))
                ||a.matchingDuration()==b.matchingDuration()&&a.matchingDuration()>600000&&a.title.length()!=b.title.length());
        if((similarTime||recent)&&(version||omitted)
                &&(suffixOnly||editionNumbers(x.title).equals(editionNumbers(y.title))
                ||captionNumbers(SingerCredits.rawTitle(a.title)).equals(captionNumbers(SingerCredits.rawTitle(b.title))))
                &&SingerCredits.supportedText(a,b,similarTime,recent,!version))return true;
        if(!sameVersion(ap,bp)){
            boolean caption=ap.versions.isEmpty()&&bp.versions.equals(Collections.singleton("live"))
                    ||bp.versions.isEmpty()&&ap.versions.equals(Collections.singleton("live"));
            return caption&&SingerCredits.contextual(a,b,close,dated,true);
        }
        boolean sameLabel=a.title.equals(b.title)&&a.title.contains(" ")&&(SingerCredits.ensemble(a.artist)||SingerCredits.ensemble(b.artist))
                ||a.title.startsWith("מחרוזת ")&&b.title.startsWith("מחרוזת ")
                ||SingerCredits.ensemble(a.title)||SingerCredits.ensemble(b.title);
        if((close||dated||evidence(a,b)>=3||sameLabel)&&SingerCredits.contextual(a,b,close,dated,false)
                &&(suffixOnly||editionNumbers(x.title).equals(editionNumbers(y.title))||captionNumbers(a.title).equals(captionNumbers(b.title))))return true;
        if(!editionNumbers(x.title).equals(editionNumbers(y.title))){
            // A literal "(1)" suffix can be a download copy marker. Do not
            // generalize to other edition numbers or to uncorroborated rows.
            if(!close)return false;
            String at=RecordingText.withoutCopy(RecordingText.filename(a.title));
            String bt=RecordingText.withoutCopy(RecordingText.filename(b.title));
            if(!editionNumbers(new Recording(at,a.artist).title).equals(editionNumbers(new Recording(bt,b.artist).title)))return false;
            return RecordingText.matches(a,b,true,dated);
        }
        boolean supported=support(a,b);
        boolean sameTitle=x.title.replace(" ","").equals(y.title.replace(" ",""));
        boolean sameCredit=x.artist.equals(y.artist)&&ap.meaningfulArtist&&bp.meaningfulArtist;
        // Variant removal can leave just "סט" in the generic identity
        // profile. The fully credited literal title still identifies the set.
        if(sameTitle&&sameCredit&&ap.meaningfulTitle&&bp.meaningfulTitle
                &&a.title.equals(b.title)&&!x.title.isEmpty())return true;
        if(sameTitle&&sameCredit&&x.title.length()==2&&Character.isLetter(x.title.charAt(0)))return true;
        if(sameTitle&&sameCredit&&MusicIdentity.batchMatcher(YEAR,x.title).matches())return true;
        if(sameTitle&&sameCredit&&!x.civil.isEmpty()&&x.civil.equals(y.civil)
                &&x.title.length()>=4&&a.title.equals(b.title))return true;
        if(sameTitle&&(MusicIdentity.nonGenericTitle(x.title)
                ||(a.title.equals(b.title)&&MusicIdentity.nonGenericTitle(a.title)))){
            if(sameCredit||SingerCredits.equivalent(a.artist,b.artist))return true;
            if(close&&Math.abs(a.matchingDuration()-b.matchingDuration())<=2500&&x.title.length()>=7
                    &&MusicIdentity.nearRomanization(a.artist,b.artist))return true;
            if(x.artist.isEmpty()&&y.artist.isEmpty()&&x.title.length()>=8&&supported
                    &&!a.title.contains("&")&&!b.title.contains("&"))return true;
            List<String> an=names(a.artist),bn=names(b.artist);
            int common=overlap(an,bn);
            if(common>0&&common==an.size()&&common==bn.size())return true;
            boolean extraCredit=common>0&&common==Math.min(an.size(),bn.size());
            boolean closeCredit=!x.artist.isEmpty()&&loose(x.artist).equals(loose(y.artist));
            if(supported&&(extraCredit||closeCredit))return true;
            if(common>0&&!extraCredit)return RecordingText.matches(a,b,close,dated);
        }
        if(sameCredit&&supported&&Math.min(x.title.length(),y.title.length())>=5
                &&loose(x.title).equals(loose(y.title)))return true;
        return MusicIdentity.compare(ap,bp).automaticMatch()||matchingDescription(a,b)
                ||RecordingText.matches(a,b,close,dated);
    }
}
