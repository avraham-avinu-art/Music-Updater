package com.musicupdater.app;

import java.util.*;
import java.util.regex.Pattern;

/** Local inference from the SingNER export. Never strips credits from display data. */
final class SingerCredits {
    private SingerCredits() {}
    private static Map<String,Integer> weights(String packed){
        Map<String,Integer> result=new HashMap<>();
        for(String entry:packed.split(" ")){
            int split=entry.indexOf(':');
            result.put(entry.substring(0,split),Integer.parseInt(entry.substring(split+1)));
        }
        return result;
    }
    private static final Map<String,Integer> given=weights(SingerLexicon.FIRST);
    private static final Map<String,Integer> family=weights(SingerLexicon.LAST);

    // Quantized two-token classifier distilled from SingNER. Require both
    // positions to carry positive evidence and a logit of at least 2.9.
    static boolean inferred(String head,String tail){
        Integer a=given.get(head),b=family.get(tail);
        return a!=null&&b!=null&&SingerLexicon.BIAS+a+b>=290;
    }
    private static final Map<String,String> names=new HashMap<>();
    // Compact keys are for complete artist fields only. Single words
    // like "מלכות" and "שירה" must not disappear from a song title.
    private static final Map<String,String> fullFields=new HashMap<>();
    private static final Set<String> first=new HashSet<>();
    private static final Pattern MARKS=Pattern.compile("[׳״'’\"]");
    private static final Pattern SECTION=Pattern.compile("\\s+[-–—|:]\\s+");
    private static final Pattern QUOTED=Pattern.compile("(?:^|\\s)[׳״'\"“]+([^׳״'\"”]{4,64})[׳״'\"”]+(?=\\s|$)");
    private static final Pattern GUEST=Pattern.compile("(?iu)\\s+(?:feat(?:uring)?\\.?|ft\\.?|בהשתתפות|מארח(?:ת|ים)? את)\\s+");
    private static final Pattern ROLE=Pattern.compile("^(?:ווקאלי|ווקלי|וואקלי|לייב|רמיקס|פלייבק|live|remix)$");
    private static final Pattern TRACK=Pattern.compile("^\\d{1,3} ");
    private static final Pattern EXTRA=Pattern.compile("(?<!\\S)(?:וחברימ|בקליפ|מרגש|חדש|סינגל|מגיש|בקאבר|בביצוע|עמ|מארח|הרשמי|הזמר|בסינגל|לקראת|בקצב|הלהיט)(?!\\S)");
    private static final Pattern CREDIT_SUFFIX=Pattern.compile("^(?:[א-ת]+ )?(?:מקהלת|תזמורת) [א-ת]+ ");
    private static final Pattern STYLE=Pattern.compile("^(?:חסידי אידיש|אלקטרוני|חסידי|אידיש|מקורי|קליפ רשמי|מחרוזת חתונה|מחרוזת|live|חופה)$");
    private static String norm(String s){
        return MusicIdentity.normalize(MusicIdentity.batchMatcher(MARKS,s).replaceAll(""));
    }
    static {
        for(String raw:SingerLexicon.NAMES)register(raw,raw);
        names.remove(norm("גדולי הזמר"));
        names.remove(norm("ילד הפלא"));
        alias("שלומי גרטנר","שלוימי גרטנר");
        alias("שמוליק וינרייך","שמוליק וינריך");
        alias("זאנוויל ויינברגר","זאנוויל וויינברגר");
        alias("מרדכי שפירא","מרדכי שפירו");
        alias("אלי מרכוס","אלי מרקוס");
        alias("שמילי לנדאו","שמילי לאנדא","שמילי לנדא");
        alias("אבי פדולינסקי","אבי פודולינסקי");
        alias("אריה לייב הורוויץ","אריה ליב הורוויץ","אריה הורוויץ");
        alias("שלום למר","שולם למר","שלום לעממער","שלום למער","שלום לעמר");
        alias("אהרלה סמט","אהר לה סאמעט","אהרלע סאמעט","אהרלה סאמעט","אהרלה סאמט","אהרלע סמט","אהרלע סאמט");
        alias("מנדי וייס","מנדי ווייס","מענדי ווייס","מנדי וויס");
        alias("בערי וועבר","בערי וועבער","בערי ובר","בערי וובר");
        alias("עקיבא גרומן","עקיבא גורמן");
        alias("משה דוד וייסמנדל","משה דוד וייסמאנדל","משה דוד וויסמנדל");
        alias("הרשי סגל","הערשי סגל");
        alias("מקהלת מלכות","מקהלת מלכות וחברים");
        alias("זאנוויל ויינברגר","זאנוויל ויינברג");
        alias("דדי גראוכר","דדי גרוכר");
        alias("אייזיק האניג","יצחק הוניג");
        fullFields.put("מבד",norm("מרדכי בן דוד"));
        for(String[] forms:ArtistAliases.FORMS){
            String canonical=norm(forms[0]);
            String target=names.getOrDefault(canonical,canonical);
            for(String form:forms){
                register(form,target);
                String compact=norm(form).replace(" ","");
                String previous=fullFields.get(compact);
                // Drop ambiguous mappings instead of relying on table order.
                fullFields.put(compact,previous==null||previous.equals(target)?target:"");
            }
        }
    }
    private static void alias(String name,String... forms){
        register(name,name);
        for(String form:forms)register(form,name);
    }
    private static void register(String form,String target){
        String key=norm(form);
        int space=key.indexOf(' ');
        if(space<1)return;
        names.put(key,norm(target));
        first.add(key.substring(0,space));
    }
    private static String whole(String artist){
        return fullFields.getOrDefault(norm(artist).replace(" ",""),"");
    }
    static boolean equivalent(String a,String b){
        String firstName=whole(a);
        // Short stage names require independent corroboration in matches().
        return !firstName.isEmpty()&&firstName.equals(whole(b))
                &&explicit(a)&&explicit(b);
    }
    private static boolean explicit(String s){
        String normal=norm(s);
        return normal.contains(" ")&&normal.length()>=6||normal.replace(" ","").equals("mbd")||normal.replace(" ","").equals("מבד");
    }
    private static void structured(String artist,Set<String> out){
        String full=whole(artist);
        if(!full.isEmpty()){out.add(full);return;}
        extract(artist,out);
    }
    // Prefer complete three-word credits. A leading conjunction is optional
    // only when the remainder matches a known name.
    private static String extract(String input,Set<String> out){
        String[] w=norm(input).split(" ");
        StringBuilder rest=new StringBuilder();
        for(int i=0;i<w.length;i++){
            boolean found=false;
            if(i+1<w.length)for(int k=0;k<2;k++){
                String head=w[i];
                if(k==1){
                    if(!head.startsWith("ו"))break;
                    head=head.substring(1);
                }
                if(!first.contains(head)&&!given.containsKey(head))continue;
                String pair=head+" "+w[i+1];
                String credit=i+2<w.length?names.get(pair+" "+w[i+2]):null;
                if(credit!=null)i+=2;
                else if((credit=names.get(pair))!=null)i++;
                else if(inferred(head,w[i+1])){credit=pair;i++;}
                else continue;
                out.add(credit);found=true;break;
            }
            if(!found)rest.append(w[i]).append(' ');
        }
        return rest.toString().trim();
    }
    static void titleHints(Set<String> keys,String title){
        String t=norm(title);
        if(t.contains("מחרוזת חנוכה")||t.contains("chanukah medley")||t.contains("hanukkah medley"))
            keys.add("t:medley:hanukkah");
    }
    static void hints(Set<String> keys,String title,String artist){
        if(!artist.isEmpty()&&title.length()>=7&&artist.length()>=6)
            keys.add("a:full-title:"+norm(title));
        Set<String> credits=new HashSet<>();
        structured(artist,credits);extract(title,credits);
        for(String credit:credits)keys.add("a:ner:"+credit);
    }
    private static final class Label {
        final Set<String> credits=new HashSet<>(),titles=new HashSet<>();
        final String raw;
        final boolean role;
        final Set<String> structured;
        Label(Song song){
            raw=RecordingText.withoutCopy(RecordingText.filename(song.title));
            role=MusicIdentity.batchMatcher(ROLE,norm(song.artist)).matches();
            structured(song.artist,credits);
            structured=new HashSet<>(credits);
            add(raw);
        }
        void add(String part){
            String text=extract(part,credits);
            if(!credits.isEmpty()&&MusicIdentity.batchMatcher(GUEST,part).find()){
                Set<String> guests=new HashSet<>();
                String[] sides=GUEST.split(part,2);
                if(sides.length==2&&extract(sides[1],guests).isEmpty()&&!guests.isEmpty())
                    text=extract(sides[0],credits);
            }
            if(text.endsWith(" ווקאלי"))text=text.substring(0,text.lastIndexOf(' '));
            text=MusicIdentity.batchMatcher(TRACK,text).replaceFirst("");
            if(credits.size()>=3)text=MusicIdentity.batchMatcher(CREDIT_SUFFIX,text).replaceFirst("");
            text=text.replace("chanukah medley","מחרוזת חנוכה").replace("hanukkah medley","מחרוזת חנוכה")
                    .replace("שיריו של ","שרימ ").replace("שיריה של ","שרימ ");
            if(text.endsWith(" live"))text=text.substring(0,text.length()-5);
            text=MusicIdentity.normalize(MusicIdentity.batchMatcher(EXTRA,text).replaceAll(" "));
            // Hebrew followed by its Yiddish gloss.
            if(text.equals("מתי ווענ"))text="מתי";
            if(text.startsWith("במחרוזת "))text=text.substring("במחרוזת ".length());
            if(text.length()>=3&&!MusicIdentity.batchMatcher(STYLE,text).matches()
                    &&MusicIdentity.nonGenericTitle(text))titles.add(text);
        }
        void sections(){
            java.util.regex.Matcher q=MusicIdentity.batchMatcher(QUOTED,raw);
            while(q.find())add(q.group(1));
            int opening=raw.lastIndexOf('(');
            if(opening>0&&raw.endsWith(")")&&raw.substring(opening).startsWith("(מחרוזת"))add(raw.substring(0,opening));
            String[] sections=SECTION.split(raw,6);
            if(sections.length<2)return;
            List<String> candidates=new ArrayList<>();
            for(String s:sections){
                Set<String> seen=new HashSet<>();
                String t=extract(s,seen);
                if(t.startsWith("מחרוזת ")&&credits.size()>=3)continue;
                if(!seen.isEmpty()||t.isEmpty()||MusicIdentity.batchMatcher(STYLE,t).matches())continue;
                candidates.add(s);
            }
            if(candidates.size()==1)add(candidates.get(0));
        }
    }
    private static boolean trailingCredit(String title){
        int space=title.indexOf(' ');
        return space<0||first.contains(title.substring(space+1))||names.containsKey("מקהלת "+title.substring(space+1));
    }
    private static Set<String> union(Set<String> a,Set<String> b){
        Set<String> result=new HashSet<>(a);result.addAll(b);return result;
    }
    // Only a third, complete credit can explain two disjoint partial credits.
    static boolean corroborates(Song a,Song b,Song full){
        Label x=new Label(a),y=new Label(b),z=new Label(full);
        if(x.structured.isEmpty()||y.structured.isEmpty()||!Collections.disjoint(x.structured,y.structured)
                ||!z.credits.containsAll(x.structured)||!z.credits.containsAll(y.structured))return false;
        x.titles.retainAll(y.titles);x.titles.retainAll(z.titles);
        return !x.titles.isEmpty();
    }
    static boolean matches(Song a,Song b,boolean close,boolean dated){
        if(!close&&!dated)return false;
        Label x=new Label(a),y=new Label(b);
        Set<String> common=new HashSet<>(x.credits);
        common.retainAll(y.credits);
        if(common.isEmpty())return false;
        int smaller=Math.min(x.credits.size(),y.credits.size());
        boolean tight=close&&Math.abs(a.durationMs-b.durationMs)<=1000;
        boolean exactTime=!x.structured.isEmpty()&&!y.structured.isEmpty()&&!a.title.equals(b.title)&&tight&&a.durationMs==b.durationMs&&a.durationMs>=600000;
        boolean misplacedRole=tight&&(x.role&&!Collections.disjoint(common,y.structured)
                ||y.role&&!Collections.disjoint(common,x.structured));
        if(!exactTime&&!misplacedRole&&(Collections.disjoint(common,x.structured)||Collections.disjoint(common,y.structured))
                &&(!tight||common.size()<2))return false;
        if(common.size()<smaller&&!exactTime&&(!tight||common.size()<2||common.size()*2<smaller))return false;
        if(!close&&!norm(a.artist).equals(norm(b.artist))&&!equivalent(a.artist,b.artist))return false;
        if(tight||dated&&common.size()==smaller){x.sections();y.sections();}
        for(String title:x.titles)if(y.titles.contains(title)&&(title.length()>=4||tight))return true;
        if(!tight)return false;
        for(String left:x.titles)for(String right:y.titles){
            List<String> l=new ArrayList<>(Arrays.asList(left.split(" ")));
            List<String> r=new ArrayList<>(Arrays.asList(right.split(" ")));
            Collections.sort(l);Collections.sort(r);
            if(l.equals(r))return true;
            if((x.structured.equals(y.structured)&&!x.structured.isEmpty()&&x.credits.equals(y.credits)
                    ||common.size()>=2&&common.size()==smaller)
                    &&Math.abs(a.durationMs-b.durationMs)<=250&&MusicIdentity.nearTitleWords(l,r))return true;
            // Sparse and full spellings must retain the same consonants,
            // token boundaries and full performer set.
            if(x.credits.equals(y.credits)&&Math.min(left.length(),right.length())>=6
                    &&left.replace("י","").equals(right.replace("י",""))
                    &&left.replace("י","").length()>=4)return true;
            if(smaller>=4&&common.size()>=2&&a.durationMs>=600000&&b.durationMs>=600000
                    &&left.split(" ")[0].equals(right.split(" ")[0])&&left.split(" ")[0].length()>=5
                    &&l.size()<=2&&r.size()<=2&&trailingCredit(left)&&trailingCredit(right))return true;
            // Very long concert titles are often cut after the first guest's
            // first name or abbreviated to the opening words by a provider.
            if(common.size()>=2&&a.durationMs>=480000&&b.durationMs>=480000){
                String shortName=left.startsWith("מחרוזת ")?left.substring(7):left;
                String extended=right.startsWith("מחרוזת ")?right.substring(7):right;
                if(shortName.length()>extended.length()){String tmp=extended;extended=shortName;shortName=tmp;}
                if(shortName.length()>=4&&extended.startsWith(shortName+" ")
                        &&Math.abs(a.durationMs-b.durationMs)<=100&&common.size()==smaller)return true;
            }
            if((common.size()>=2||smaller==1&&Math.min(a.durationMs,b.durationMs)>=600000)&&Math.abs(l.size()-r.size())==1){
                List<String> more=l.size()>r.size()?l:r,less=more==l?r:l;
                if(more.remove("מחרוזת")&&more.equals(less))return true;
                // A truncated guest list may leave a lone first/last name.
                if(common.size()>=3&&String.join("",less).length()>=5){
                    more=new ArrayList<>(l.size()>r.size()?l:r);
                    for(String word:less)more.remove(word);
                    if(more.size()==1)for(String credit:union(x.credits,y.credits))
                        if(Arrays.asList(credit.split(" ")).contains(more.get(0)))return true;
                }
            }
        }
        return false;
    }
}
