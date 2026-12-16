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
    private static final class Recording {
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
        if(x>0&&y>0&&Math.abs(x-y)<=Math.max(x,y)/10)score+=2;
        if(a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<10000)
            score+=Math.abs(a.matchingDuration()-b.matchingDuration())<=1000?8:closeAudio(a,b)?7:6;
        if(nearDate(a,b))score+=recentRelease(a,b,closeAudio(a,b))?6:2;
        return score;
    }
    static int bestEvidence(Song incoming,List<Song> group){
        int best=-1;
        for(Song member:group)best=Math.max(best,evidence(incoming,member));
        return best;
    }
    private static boolean support(Song a,Song b){return evidence(a,b)>0;}
    private static final Pattern ARTIST_SEPARATOR=Pattern.compile(
            "(?iu)\\s*[,;،&+/]\\s*|\\s+(?:feat\\.?|ft\\.?|featuring|יחד עם|עם|בדואט|מארח(?:ת|ים)? את|מארח(?:ים)?|בהשתתפות|ו-|x|vs\\.?|ו)\\s+");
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
    static Set<String> artistKeys(Song song,MusicIdentity.Profile profile){
        Set<String> original=MusicIdentity.candidateArtistKeys(profile);
        if(CompressedFile.is(song))return original;
        List<String> names=names(song.artist);

        Set<String> keys=new LinkedHashSet<>(original);
        addArtistHints(keys,song.title,song.artist,names);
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
        SingerCredits.hints(keys,title,artist);
        String name=clean(artist);
        if(!name.isEmpty())keys.add("a:credit:"+loose(name));
        else if(!title.isEmpty())keys.add("a:unsigned:"+loose(new Recording(title,artist).title));
        for(String part:people)keys.add("a:person:"+loose(part));
    }
    static void addTitleHints(Set<String> keys,String title,String artist){
        RecordingText.titleHints(keys,title,artist);
        String key=loose(new Recording(title,artist).title);
        if(!key.isEmpty())keys.add("t:clean:"+key);
    }
    static Set<String> titleKeys(Song song,MusicIdentity.Profile profile){
        Set<String> original=MusicIdentity.candidateTitleKeys(profile);
        if(CompressedFile.is(song))return original;
        Set<String> keys=new LinkedHashSet<>(original);
        RecordingText.titleHints(keys,song.title,song.artist);
        // Coarse adjacent duration buckets only retrieve candidates. Matching
        // still requires independent evidence from the performer and title.
        if(song.matchingDuration()>0){
            long bucket=song.matchingDuration()/10000;
            keys.add("t:duration:"+bucket);
            keys.add("t:duration:"+(bucket+1));
        }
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
    static String literalKey(Song s){
        return s.artist.length()+":"+s.artist+s.title;
    }
    // Preserve all-pairs checks. Accept disjoint partial credits only if
    // a full credit independently verifies both with sub-second agreement.
    static boolean literalAlias(Song incoming,MusicIdentity.Profile profile,Song conflict,List<Song> group){
        if(group.size()<2||CompressedFile.is(conflict))return false;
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
    static boolean compatible(Song a,MusicIdentity.Profile ap,Song b,MusicIdentity.Profile bp){
        if(CompressedFile.is(a)||CompressedFile.is(b)||ap==null||bp==null||ap.inputLimited||bp.inputLimited)return false;
        Recording x=recording(a),y=recording(b);
        if(x.conflicts(y))return false;
        boolean close=closeAudio(a,b),dated=nearDate(a,b);
        boolean similarTime=a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<10000;
        boolean recent=recentRelease(a,b,similarTime);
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
