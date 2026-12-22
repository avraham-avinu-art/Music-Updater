package com.musicupdater.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** A second interpretation of provider text. Structured credits on either side
 * can explain words embedded in the other title, including reversed labels.
 * Index hints are generated independently before any pair is available. */
final class RecordingText {
    private RecordingText(){}
    private static final Pattern AUDIO=Pattern.compile("(?i)\\.(?:mp3|m4a|aac|flac|ogg|opus|wav|wma)(?:\\s*\\(\\d+\\))?\\s*$");
    private static final Pattern COPY=Pattern.compile("\\s*\\(1\\)\\s*$");
    private static final Pattern COPY_WORD=Pattern.compile("(?iu)(?:\\s*[-_–—]\\s*|\\s+)(?:copy|עותק)(?:\\s*\\(?\\d{1,3}\\)?)?\\s*$");
    private static final Pattern TRACK=Pattern.compile("^\\s*\\d{1,3}[\\s._\\-)]+(?=\\p{L})");
    private static final Pattern QUOTES=Pattern.compile("[\"״׳'’‘“”]");
    private static final Pattern SUFFIX=Pattern.compile("\\s*[(\\[][^()\\[\\]]{2,100}[)\\]]\\s*$");
    private static final Pattern METADATA=Pattern.compile("(?i)(?:\\s+[a-z][a-z ]*)?mp3\\s*\\d{2,3}k\\s*$");
    private static final Pattern TRANSLATION=Pattern.compile("(?i)(?<=[א-ת])[\\s._|]+[a-z][a-z .'-]{4,}\\d{0,3}\\s*$");
    private static final Pattern QUOTED_TITLE=Pattern.compile("(?:[\"״“]|'{2})([^\"״“”]{3,90})(?:[\"״”]|'{2})\\s*$");
    private static final Pattern SHARED_SURNAME=Pattern.compile("^([א-ת]{2,})\\s+(?:&\\s*|ו)([א-ת]{2,})\\s+([א-ת]{3,})$");
    private static final Pattern DIVIDER=Pattern.compile("\\s+[-–—|:]\\s+");
    private static final Set<String> FILLER=new HashSet<>(Arrays.asList(
            "בסינגל","בסינגלימ","סינגל","חדש","החדש","בביצוע","בקליפ","הקליפ","רשמי","הרשמי",
            "מקורי","במקור","הזמר","מגיש","במחרוזת","מתוכ","הלהיט","משחרר","מארח","מארחימ",
            "עמ","בשיתופ","לקראת","הפלא","ילד","וחברימ","קליפ","מחדש","קאבר","בדואט","720p","1080p"));
    private static final Pattern PERCENT=Pattern.compile("(?<![0-9.,])([0-9]{1,3}) *%");
    private static final String[] UNITS={"אפס","אחד","שני","שלושה","ארבעה","חמישה","שישה","שבעה","שמונה","תשעה"};
    private static final String[] TENS={"","עשרה","עשרים","שלושים","ארבעים","חמישים","שישים","שבעים","שמונים","תשעים"};
    private static String count(int n){
        if(n==100)return "מאה";
        if(n<10)return UNITS[n];
        if(n%10==0)return TENS[n/10];
        if(n<20)return (n==12?"שנים":UNITS[n%10])+" עשר";
        return TENS[n/10]+" ו"+UNITS[n%10];
    }
    private static String percentages(String text){
        if(text.indexOf('%')<0)return text;
        java.util.regex.Matcher m=PERCENT.matcher(text);
        StringBuffer result=new StringBuffer();
        while(m.find()){
            int n=Integer.parseInt(m.group(1));
            if(n<=100)m.appendReplacement(result,n==1?"אחוז אחד":count(n)+(n==100?" אחוז":" אחוזים"));
        }
        return m.appendTail(result).toString();
    }
    private static final Pattern DOMAIN=Pattern.compile("(?iu)(?<![\\p{L}0-9])(?:https?://)?(?:[a-z0-9_-]+\\.)+(?!mp3\\b|flac\\b|wav\\b|m4a\\b|ogg\\b|aac\\b|opus\\b)[a-z]{2,12}\\b(?:/[^\\s\\]\\)]*)?");
    static String withoutSite(String raw){
        if(raw==null||raw.indexOf('.')<0)return raw;
        return DOMAIN.matcher(raw).replaceAll(" ").replaceAll("\\[\\s*\\]|\\(\\s*\\)"," ").trim();
    }
    static String withoutAudioExtension(String raw){
        return MusicIdentity.batchMatcher(AUDIO,raw).replaceFirst("");
    }
    static String filename(String raw){
        raw=withoutSite(raw);
        String text=withoutAudioExtension(raw);
        String base=MusicIdentity.batchMatcher(COPY_WORD,text).replaceFirst("");
        if(!base.equals(text)&&MusicIdentity.nonGenericTitle(base))text=base;
        text=MusicIdentity.batchMatcher(METADATA,text).replaceFirst("");
        return percentages(MusicIdentity.batchMatcher(TRANSLATION,text).replaceFirst(""))
                .replace("וואקלי","ווקאלי").replace("ווקלי","ווקאלי");
    }
    static String withoutCopy(String raw){return MusicIdentity.batchMatcher(COPY,raw).replaceFirst("");}
    private static String normalize(String text){
        return MusicIdentity.normalize(MusicIdentity.batchMatcher(QUOTES,text).replaceAll(""));
    }
    private static String token(String word){
        if(word.length()>3&&word.charAt(0)=='ו'&&word.charAt(1)!='ו')return word.substring(1);
        return word;
    }
    private static String[] words(String text){
        String[] parts=normalize(text).split(" ");
        for(int i=0;i<parts.length;i++)parts[i]=token(parts[i]);
        return parts;
    }
    private static void phrases(Set<String> out,String text){
        String[] parts=words(text);
        for(int i=1;i<Math.min(parts.length,36);i++){
            if(parts[i-1].length()+parts[i].length()>=5)out.add("a:phrase:"+parts[i-1]+" "+parts[i]);
        }
    }
    static void artistHints(Set<String> out,String title,String artist){
        phrases(out,artist);
        java.util.regex.Matcher family=MusicIdentity.batchMatcher(SHARED_SURNAME,artist);
        if(family.matches())phrases(out,family.group(1)+" "+family.group(3));
        phrases(out,title);
    }
    static void titleHints(Set<String> out,String title,String artist){
        SingerCredits.titleHints(out,title,artist);
        String[] tokens=words(filename(title));
        for(int i=0;i<Math.min(tokens.length,32);i++){
            String word=tokens[i];
            if(word.length()>=3&&!FILLER.contains(word))out.add("t:term:"+word);
        }
        if(!artist.isEmpty())out.add("t:fields:"+fields(title,artist));
    }
    private static String fields(String title,String artist){
        String[] all=words(filename(title)+" "+artist);
        Arrays.sort(all);
        return String.join(" ",all);
    }
    private static boolean contains(String[] text,String[] name,int at){
        if(at+name.length>text.length)return false;
        for(int j=0;j<name.length;j++){
            String a=name[j],b=text[at+j];
            if(a.equals(b))continue;
            if(a.length()<4||b.length()<4||Math.abs(a.length()-b.length())>1
                    ||!a.replace("י","").replace("ו","").equals(b.replace("י","").replace("ו","")))return false;
        }
        return true;
    }
    private static boolean mentions(String[] text,String[] name){
        for(int i=0;i<text.length;i++)if(contains(text,name,i))return true;
        return false;
    }
    private static final class Side {
        final String raw;
        final String[] text;
        final Set<String> credits=new LinkedHashSet<>();
        final List<List<String>> titles=new ArrayList<>();
        Side(Song s){
            raw=MusicIdentity.batchMatcher(TRACK,withoutCopy(filename(s.title))).replaceFirst("");
            text=words(raw);
            java.util.regex.Matcher family=MusicIdentity.batchMatcher(SHARED_SURNAME,s.artist.trim());
            if(family.matches()){
                credits.add(normalize(family.group(1)+" "+family.group(3)));
                credits.add(normalize(family.group(2)+" "+family.group(3)));
                return;
            }
            for(String name:CatalogDuplicateMatch.names(s.artist)){
                String[] n=words(name);
                if(n.length>=2&&n.length<=5)credits.add(String.join(" ",n));
            }
        }
        void interpret(List<String[]> people){
            add(raw,people);
            java.util.regex.Matcher quoted=MusicIdentity.batchMatcher(QUOTED_TITLE,raw);
            if(quoted.find())add(quoted.group(1),people);
            String plain=MusicIdentity.batchMatcher(SUFFIX,raw).replaceFirst("");
            if(!plain.equals(raw))add(plain,people);
            String[] sections=DIVIDER.split(raw,4);
            if(sections.length>1)for(String section:sections){
                String[] sectionWords=words(section);
                for(String[] person:people)if(mentions(sectionWords,person)&&person.length>=2){
                    // A credit section can include guests absent from both artist fields.
                    if(sections.length==2)
                        add(section.equals(sections[0])?sections[1]:sections[0],people);
                    break;
                }
            }
        }
        void prefixBeforeCredits(List<String[]> people){
            for(int i=0;i<text.length;i++)for(String[] name:people){
                if(!contains(text,name,i))continue;
                if(i>=2&&i<=6&&i+name.length<text.length)
                    add(String.join(" ",Arrays.copyOf(text,i)),people);
                return;
            }
        }
        void add(String value,List<String[]> people){
            String[] parts=words(value);
            List<String> remaining=new ArrayList<>();
            for(int i=0;i<parts.length;){
                int skip=0;
                for(String[] name:people)if(name.length>skip&&contains(parts,name,i))skip=name.length;
                if(skip>0){i+=skip;continue;}
                if(!people.isEmpty()&&parts[i].equals("מקהלת")&&i+1<parts.length&&parts.length>2){i+=2;continue;}
                if(i==0&&parts.length>2&&people.size()>1){
                    // An abbreviated surname often precedes a complete choir credit.
                    boolean surname=false;
                    for(String[] name:people)if(name.length==2&&name[1].equals(parts[i])&&parts[i].length()>=4)surname=true;
                    if(surname){i++;continue;}
                }
                String word=parts[i++];
                if(!word.isEmpty()&&!FILLER.contains(word))remaining.add(word);
            }
            if(remaining.isEmpty()||remaining.size()>30||titles.contains(remaining))return;
            if(MusicIdentity.nonGenericTitle(String.join(" ",remaining)))titles.add(remaining);
        }
    }
    private static boolean similar(List<String> x,List<String> y,boolean close){
        if(x.equals(y))return true;
        List<String> shortList=x.size()<=y.size()?x:y;
        List<String> extra=new ArrayList<>(x.size()<=y.size()?y:x);
        for(String word:shortList)if(!extra.remove(word))return false;
        if(extra.isEmpty())return true;
        if(close&&extra.size()==1&&extra.get(0).equals("מחרוזת")&&String.join("",shortList).length()>=5)return true;
        if(shortList.size()<2||String.join("",shortList).length()<6)return false;
        if(extra.size()==1&&Arrays.asList("אני","אתה","את","אנחנו","הוא","היא").contains(extra.get(0)))return true;
        return close&&shortList.size()>=3&&extra.size()==1;
    }
    static boolean matches(Song a,Song b,boolean close,boolean dated){
        if(!close&&!dated)return false;
        if(SingerCredits.matches(a,b,close,dated))return true;
        Side x=new Side(a),y=new Side(b);
        if(x.credits.isEmpty()&&y.credits.isEmpty())return false;
        if(!x.credits.isEmpty()&&!y.credits.isEmpty()
                &&normalize(x.raw).equals(normalize(b.artist))&&normalize(y.raw).equals(normalize(a.artist))
                &&MusicIdentity.nonGenericTitle(x.raw)&&MusicIdentity.nonGenericTitle(y.raw))return true;
        // Bulk uploads may share a date even when the only shared name
        // appears in promotional text. Require audio support in that case.
        if(!close&&Collections.disjoint(x.credits,y.credits))return false;
        Set<String> names=new LinkedHashSet<>(x.credits);
        names.addAll(y.credits);
        List<String[]> people=new ArrayList<>();
        for(String name:names){
            String[] parts=name.split(" ");
            people.add(parts);
            if(mentions(x.text,parts))x.credits.add(name);
            if(mentions(y.text,parts))y.credits.add(name);
        }
        Set<String> common=new HashSet<>(x.credits);
        common.retainAll(y.credits);
        if(common.isEmpty())return false;
        int smaller=Math.min(x.credits.size(),y.credits.size());
        if(common.size()<smaller&&(!close||common.size()<2||common.size()*2<smaller))return false;
        // Reject contradictory guests even when the primary artist is shared.
        // Full credit overlap can also be a coordinated first-name pair.
        for(Side side:Arrays.asList(x,y)){
            for(String section:DIVIDER.split(side.raw,4)){
                java.util.regex.Matcher family=MusicIdentity.batchMatcher(SHARED_SURNAME,section.trim());
                if(family.matches()&&common.contains(normalize(family.group(1)+" "+family.group(3))))
                    people.add(words(section));
            }
        }
        x.interpret(people);y.interpret(people);
        if(close){
            x.prefixBeforeCredits(people);
            y.prefixBeforeCredits(people);
        }
        if(close&&common.size()>=2){
            for(Side side:Arrays.asList(x,y)){
                String[] sections=DIVIDER.split(side.raw,3);
                if(sections.length==2&&words(sections[0]).length>=2&&words(sections[1]).length==1)
                    side.add(sections[0],people);
            }
        }
        for(List<String> left:x.titles)for(List<String> right:y.titles)
            if(similar(left,right,close))return true;
        return false;
    }
}
