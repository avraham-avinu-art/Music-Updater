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
    private static final Pattern DESCRIPTION=Pattern.compile(
            "(?iu)\\s*[-–—:|,(\\[]?\\s*(?:רצועה\\s+אחת\\s+ברצף|רצועה\\s+אחת\\s+רצופה)\\s*[)\\]]?\\s*$");
    private static final Pattern YEAR=Pattern.compile(
            "(?iu)(?:\\s+|\\s*[-–—:,(\\[]\\s*)((?:19|20)\\d{2}|(?:ה[\"״׳']?)?תש[א-ת]?[\"״׳']?[א-ת])\\s*[)\\]]?\\s*$");
    private static final Pattern ARTIST_SEPARATOR=Pattern.compile(
            "(?iu)\\s*[,;،&+/]\\s*|\\s+(?:feat\\.?|ft\\.?|יחד עם|מארח(?:ים)?|ו)\\s+");
    // A conjunction attached to a second Hebrew full name is common in credits.
    // Do not split an ordinary two-word name or an arbitrary word containing vav.
    private static final Pattern JOINED_ARTIST=Pattern.compile(
            "^(.+?\\s+\\S+)\\s+ו([א-ת]{2,}\\s+\\S+(?:\\s+\\S+)*)$");
    private static final Pattern HEBREW=Pattern.compile("[א-ת]+");
    private CatalogDuplicateMatch(){}

    private static final class Title {
        final String base,year;
        final boolean description;
        Title(String base,String year,boolean description){this.base=base;this.year=year;this.description=description;}
    }
    private static Title title(String raw){
        String value=raw==null?"":raw.trim(),year="";
        boolean description=false;
        // Accept only explicitly recognized suffixes, not arbitrary extra words,
        // numeric editions, track numbers, or arbitrary parenthesized subtitles.
        for(int i=0;i<3;i++){
            String clean=DESCRIPTION.matcher(value).replaceFirst("").trim();
            if(!clean.equals(value)){description=true;value=clean;continue;}
            Matcher match=YEAR.matcher(value);
            if(year.isEmpty()&&match.find()){
                year=MusicIdentity.normalize(match.group(1)).replace(" ","");
                value=value.substring(0,match.start()).trim();
                continue;
            }
            break;
        }
        String base=MusicIdentity.normalize(value);
        if(base.replace(" ","").length()<7)return new Title("",year,description);
        return new Title(base,year,description);
    }
    private static List<String> names(String raw){
        if(raw==null||raw.isEmpty()||raw.length()>512||MusicIdentity.websiteCredit(raw))return Collections.emptyList();
        LinkedHashSet<String> names=new LinkedHashSet<>();
        String[] pieces=ARTIST_SEPARATOR.split(raw.trim(),-1);
        if(pieces.length>12)return Collections.emptyList();
        for(int i=0;i<pieces.length;i++){
            String part=pieces[i].trim();
            if(i>0&&part.matches("^ו[א-ת]{2,}\\s+.+$"))part=part.substring(1);
            Matcher joined=JOINED_ARTIST.matcher(part);
            if(joined.matches()){
                addName(names,joined.group(1));addName(names,joined.group(2));
            }else addName(names,part);
        }
        return new ArrayList<>(names);
    }
    private static void addName(Set<String> names,String raw){
        String name=MusicIdentity.normalize(raw);
        if(name.replace(" ","").length()>=6&&!name.equals("אמנימ שונימ")&&!name.equals("לא ידוע")
                &&!name.equals("various artists")&&!name.equals("unknown artist"))names.add(name);
    }
    // Keep the first name literal and only permit a limited insertion/deletion
    // of medial Hebrew spelling letters in the surname. Never drop consonants.
    private static String weakName(String name){
        String[] words=name.split(" ");
        if(words.length!=2||!HEBREW.matcher(words[0]).matches()||!HEBREW.matcher(words[1]).matches()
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
    private static boolean eligible(Song song,MusicIdentity.Profile profile){
        return !CompressedFile.is(song)&&song.durationMs>0&&profile!=null&&profile.versions.isEmpty();
    }
    static Set<String> artistKeys(Song song,MusicIdentity.Profile profile){
        Set<String> original=MusicIdentity.candidateArtistKeys(profile);
        if(CompressedFile.is(song))return original;
        List<String> names=names(song.artist);
        if(names.isEmpty())return original;
        Set<String> keys=new LinkedHashSet<>(original);
        for(String name:names){
            keys.add("a:recording:"+name);
            String weak=weakName(name);if(!weak.isEmpty())keys.add("a:recording-weak:"+weak);
        }
        return keys;
    }
    static Set<String> titleKeys(Song song,MusicIdentity.Profile profile){
        Set<String> original=MusicIdentity.candidateTitleKeys(profile);
        if(CompressedFile.is(song))return original;
        Set<String> keys=new LinkedHashSet<>(original);
        String base=title(song.title).base;
        if(!base.isEmpty())keys.add("t:recording:"+base);
        String core=recordingCore(song);
        if(!core.isEmpty())keys.add("t:recording-full:"+core);
        String normalized=MusicIdentity.normalize(song.title);
        if(MusicIdentity.nonGenericTitle(normalized))keys.add("t:recording-exact:"+normalized);
        if(song.durationMs>0&&!core.isEmpty()){
            String[] words=core.split(" ");
            if(words.length>=2)keys.add("t:recording-prefix:"+words[0]+" "+words[1]);
        }
        return keys;
    }
    private static String recordingCore(Song song){
        String base=title(song.title).base;
        String artist=MusicIdentity.normalize(song.artist);
        if(!artist.isEmpty()&&base.startsWith(artist+" "))base=base.substring(artist.length()+1);
        if(song.durationMs>=600000&&base.startsWith("סט "))base=base.substring(3);
        if(song.durationMs>=600000&&base.startsWith("א "))base=base.substring(2);
        return base.replace(" ","").length()>=7?base:"";
    }
    private static List<String> editionNumbers(String core){
        List<String> result=new ArrayList<>();
        Matcher digits=Pattern.compile("\\d+").matcher(core);
        while(digits.find())result.add(digits.group());
        return result;
    }
    private static boolean matchingMeasuredRecording(Song a,MusicIdentity.Profile ap,Song b,MusicIdentity.Profile bp){
        if(ap==null||bp==null||a.durationMs<=0||b.durationMs<=0||!ap.versions.equals(bp.versions))return false;
        List<String> an=names(a.artist),bn=names(b.artist);
        if(an.isEmpty()||!new LinkedHashSet<>(an).equals(new LinkedHashSet<>(bn)))return false;
        String ac=recordingCore(a),bc=recordingCore(b);
        if(ac.isEmpty()||bc.isEmpty())return false;
        long difference=Math.abs(a.durationMs-b.durationMs);
        if(ac.equals(bc))return difference<=1100;
        if(difference>1100)return false;
        String shorter=ac.length()<=bc.length()?ac:bc,longer=ac.length()<=bc.length()?bc:ac;
        String expanded=ac.length()<=bc.length()?b.title:a.title;
        boolean marked=expanded.contains(" - ")||expanded.contains(" – ")||expanded.contains(" — ")||expanded.contains(" | ")||expanded.contains("(");
        return shorter.replace(" ","").length()>=8&&shorter.split(" ").length>=2
                &&longer.startsWith(shorter+" ")&&editionNumbers(ac).equals(editionNumbers(bc))
                &&(Math.min(a.durationMs,b.durationMs)>=600000||marked);
    }
    static boolean compatible(Song a,MusicIdentity.Profile ap,Song b,MusicIdentity.Profile bp){
        if(CompressedFile.is(a)||CompressedFile.is(b)||!DuplicateDetector.compatibleDuration(a.durationMs,b.durationMs))return false;
        Title at=title(a.title),bt=title(b.title);
        // Long compilations may have identical titles and credits yet contain
        // different material. The legacy relative 2% tolerance is too wide
        // for these recordings (e.g. over a minute on an hour-long file).
        if(a.durationMs>0&&b.durationMs>0&&Math.max(a.durationMs,b.durationMs)>=600000
                &&Math.abs(a.durationMs-b.durationMs)>2500)return false;
        // An explicitly continuous recording and an unmeasured file must not
        // form a metadata-only group before the measured alternate arrives.
        // Exact file ID/checksum matches are handled separately by callers.
        if((at.description||bt.description)&&(a.durationMs<=0||b.durationMs<=0))return false;
        // Two explicitly different years are meaningful even if a spelling
        // matcher would otherwise mistake them for a one-letter variation.
        if(!at.year.isEmpty()&&!bt.year.isEmpty()&&!at.year.equals(bt.year))return false;
        boolean yearDifference=!at.year.equals(bt.year);
        if(!yearDifference&&(MusicIdentity.compare(ap,bp).automaticMatch()||matchingMeasuredRecording(a,ap,b,bp)))return true;
        // Short non-generic titles with the same complete credit can match
        // before duration is measured. Explicit versions stay separate.
        if(!yearDifference&&ap!=null&&bp!=null&&!ap.inputLimited&&!bp.inputLimited
                &&ap.versions.isEmpty()&&bp.versions.isEmpty()
                &&ap.meaningfulArtist&&bp.meaningfulArtist
                &&MusicIdentity.nonGenericTitle(a.title)
                &&MusicIdentity.normalize(a.title).equals(MusicIdentity.normalize(b.title))
                &&!names(a.artist).isEmpty()&&new LinkedHashSet<>(names(a.artist)).equals(new LinkedHashSet<>(names(b.artist))))return true;
        if(!eligible(a,ap)||!eligible(b,bp)||at.base.isEmpty()||!at.base.equals(bt.base))return false;
        long difference=Math.abs(a.durationMs-b.durationMs);
        long limit=Math.min(1500,Math.max(250,Math.min(a.durationMs,b.durationMs)/200));
        if(difference>limit)return false;
        boolean exactSize=a.size>0&&a.size==b.size;
        List<String> an=names(a.artist),bn=names(b.artist);
        if(an.isEmpty()||bn.isEmpty())return false;
        int common=overlap(an,bn);
        boolean subset=common==Math.min(an.size(),bn.size());
        // A differing year may represent another recording; require extra
        // independent evidence. Different partial credits likewise need either
        // identical bytes in length or two shared names and near-identical time.
        boolean exactCredits=an.size()==bn.size()&&new LinkedHashSet<>(an).equals(new LinkedHashSet<>(bn));
        // A rounded source duration can differ by one second for the same
        // long recording. Permit that only with identical complete credits,
        // an exact base title and no contradictory measured file size.
        boolean roundedLong=exactCredits&&Math.min(a.durationMs,b.durationMs)>=600000
                &&difference<=1100&&(a.size<=0||b.size<=0);
        if(yearDifference&&(!subset||(!exactSize&&difference>100&&!roundedLong)))return false;
        return common>0&&(subset||exactSize||common>=2&&difference<=100);
    }
}
