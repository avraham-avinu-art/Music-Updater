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
    private static final Pattern TAIL=Pattern.compile(" (?:מתוכ|התזמורת|קמפיינ|בחסות|לכבוד אירוע) .+$");
    private static final Pattern FOREIGN=Pattern.compile("[a-z]+");
    private static final Pattern HEBREW=Pattern.compile("[א-ת]+");
    private static final Pattern DECORATION=Pattern.compile("^(?:בדואט(?: מיוחד)?|שואלימ|שרימ|מבצעימ|מחדשים) | (?:גרסה אקוסטית|אקוסטי)$");
    private static final Pattern EXPORT=Pattern.compile("[.]\\d{3}$");
    private static final Pattern ENSEMBLE=Pattern.compile("(?:^| )ו?ה?(?:סימפונית|תזמורת|מקהלת|אנסמבל|הרכב) ");
    static boolean ensemble(String text){return ENSEMBLE.matcher(text).find();}

    // Remove a trailing guest only if it is explicitly credited on the other side.
    private static Set<String> variants(Label label,String otherArtist){
        Set<String> result=new HashSet<>();
        String people=" "+norm(otherArtist)+" ";
        for(String t:label.titles){
            String v=EXPORT.matcher(label.raw).find()?t.replaceFirst(" [0-9]{3}$",""):t;
            v=TAIL.matcher(v).replaceFirst("");
            v=DECORATION.matcher(v).replaceAll("");
            v=v.replaceFirst("^(?:ועוד )?במחרוזת (?:שירי )?","מחרוזת ").replaceAll("יי(?= |$)","י");
            int suffix=v.lastIndexOf(" ו");
            if(suffix>0&&v.length()-suffix>=5&&people.contains(" "+v.substring(suffix+2)+" "))v=v.substring(0,suffix);
            result.add(v);
            if(HEBREW.matcher(v).find()&&FOREIGN.matcher(v).find()){
                result.add(norm(FOREIGN.matcher(v).replaceAll(" ")));
                result.add(norm(HEBREW.matcher(v).replaceAll(" ")));
            }
        }
        return result;
    }
    // A source may split a surname at the artist/title boundary, or repeat it in full.
    // Accept the repair only when the resulting complete artist exists in the lexicon.
    private static String repaired(String artist,String title){
        String a=norm(artist),t=norm(title);
        int space=t.indexOf(' '),last=a.lastIndexOf(' ');
        if(space<1||last<1)return a+" "+t;
        String head=t.substring(0,space),surname=a.substring(last+1);
        String candidate=head.startsWith(surname)?a.substring(0,last+1)+head:a+head;
        if(!candidate.equals(a)&&names.containsKey(candidate))return candidate+t.substring(space);
        return a+" "+t;
    }
    private static boolean sameRepairedName(String a,String b){
        return a.equals(b)||a.startsWith(b+" בנ ")||b.startsWith(a+" בנ ");
    }
    private static boolean parallelLanguages(String a,String b){
        return FOREIGN.matcher(a).find()&&!HEBREW.matcher(a).find()
                &&HEBREW.matcher(b).find()&&!FOREIGN.matcher(b).find();
    }
    // Compare Hebrew possessive and imperative inflections only with a short expansion.
    private static boolean inflected(String shortForm,String full){
        int space=full.indexOf(' ');
        return shortForm.endsWith("י")&&!shortForm.contains(" ")&&space==shortForm.length()+1
                &&full.length()-space<=12&&full.startsWith(shortForm.substring(0,shortForm.length()-1)+"ני ");
    }
    private static boolean eventCaption(String full,String base){
        return full.startsWith(base+" מתוכ הופעה ")||full.startsWith(base+" מתוכ מופע ");
    }
    private static boolean shortMedleyLabel(String t){
        return t.startsWith("מחרוזת ")&&t.split(" ").length<=3;
    }
    static boolean contextual(Song a,Song b,boolean close,boolean dated,boolean liveCaption){
        boolean tight=close&&Math.abs(a.durationMs-b.durationMs)<=1000;
        Label x=new Label(a),y=new Label(b);
        Set<String> shared=new HashSet<>(x.credits);
        shared.retainAll(y.credits);
        if(shared.isEmpty()){
            return close&&!liveCaption&&!norm(a.artist).equals(norm(b.artist))
                    &&sameRepairedName(repaired(a.artist,a.title),repaired(b.artist,b.title));
        }
        String tx=norm(a.title),ty=norm(b.title);
        if(liveCaption)return tight&&dated&&x.structured.equals(y.structured)&&!x.structured.isEmpty()
                &&(eventCaption(tx,ty)||eventCaption(ty,tx));
        if(norm(a.artist).equals(norm(b.artist))&&tx.contains(" ")&&ty.contains(" ")
                &&(ensemble(tx)&&tx.endsWith(" "+ty)||ensemble(ty)&&ty.endsWith(" "+tx)))return true;
        if(tx.equals(ty)){
            String ax=" "+norm(a.artist)+" ",ay=" "+norm(b.artist)+" ";
            if(!ax.contains(ay)&&!ay.contains(ax))return false;
            if(tx.startsWith("מחרוזת ")&&!close&&!dated
                    &&!(a.durationMs>0&&b.durationMs>0&&Math.abs(a.durationMs-b.durationMs)<=Math.max(a.durationMs,b.durationMs)/10))return false;
            return tx.contains(" ")&&MusicIdentity.nonGenericTitle(tx)
                    &&(x.structured.containsAll(y.structured)||y.structured.containsAll(x.structured))
                    &&!Collections.disjoint(x.structured,y.structured);
        }
        if(tight&&tx.startsWith("מחרוזת ")&&ty.startsWith("מחרוזת ")&&shared.size()>=2
                &&tx.replace("להיטי ","").replace(" באנגלית","").equals(ty.replace("להיטי ","").replace(" באנגלית","")))return true;
        if(tight&&tx.length()>=4&&ty.length()>=4&&!Collections.disjoint(x.structured,y.structured)
                &&(inflected(ty,tx)||inflected(tx,ty)))return true;
        if(tight&&shared.size()>=2&&x.credits.equals(y.credits)&&!Collections.disjoint(x.structured,y.structured)
                &&(parallelLanguages(tx,ty)||parallelLanguages(ty,tx)))return true;
        if(shortMedleyLabel(tx)&&shortMedleyLabel(ty)&&dated&&!Collections.disjoint(x.structured,y.structured)
                &&a.durationMs>0&&b.durationMs>0&&Math.abs(a.durationMs-b.durationMs)<=20000){
            Set<String> words=new HashSet<>(Arrays.asList(norm(a.artist).split(" ")));
            words.retainAll(Arrays.asList(norm(b.artist).split(" ")));
            if(words.size()>=3)return true;
        }
        if(tight&&a.durationMs>=600000&&a.durationMs==b.durationMs
                &&(norm(a.artist+" "+a.title).contains("מקהלת "+ty)
                ||norm(b.artist+" "+b.title).contains("מקהלת "+tx))
                &&Math.min(x.credits.size(),y.credits.size())>=2)return true;
        if(!close&&!dated&&!(a.durationMs>0&&b.durationMs>0&&Math.abs(a.durationMs-b.durationMs)<=10000))return false;
        if(!tight&&(Collections.disjoint(shared,x.structured)||Collections.disjoint(shared,y.structured)))return false;
        if(Collections.disjoint(x.structured,y.structured)
                &&(!x.structured.isEmpty()&&!y.structured.isEmpty()||!tight))return false;
        if(close||dated){x.sections();y.sections();}
        Set<String> left=variants(x,b.artist),right=variants(y,a.artist);
        for(String l:left)for(String r:right){
            if(l.length()<3||r.length()<3)continue;
            if(l.equals(r)&&MusicIdentity.nonGenericTitle(l)){
                if(shared.size()==Math.min(x.credits.size(),y.credits.size())&&(tight||l.contains(" ")||close&&dated))return true;
                if(tight&&l.contains(" ")&&(x.structured.equals(y.structured)||tx.contains("שירו של ")||ty.contains("שירו של ")))return true;
            }
            if(norm(a.artist).equals(norm(b.artist))&&l.length()>=5&&r.length()>=5
                    &&(l.startsWith(r+" בנ ")||r.startsWith(l+" בנ ")
                    ||tight&&(l.startsWith(r+" ")&&a.title.contains("(")||r.startsWith(l+" ")&&b.title.contains("("))))return true;
        }
        return false;
    }

    static void titleHints(Set<String> keys,String title,String artist){
        String t=norm(title);
        if(t.length()>=4&&(t.contains("ני ")||t.endsWith("י")&&!t.contains(" ")))
            keys.add("t:stem:"+t.substring(0,3));
        Set<String> credits=new HashSet<>();
        structured(artist,credits);extract(title,credits);
        if(credits.size()>=2){
            List<String> sorted=new ArrayList<>(credits);
            Collections.sort(sorted);
            keys.add("t:lineup:"+sorted);
        }
        if(shortMedleyLabel(t))keys.add("t:medley:short");
        if(t.contains("מחרוזת חנוכה")||t.contains("chanukah medley")||t.contains("hanukkah medley"))
            keys.add("t:medley:hanukkah");
    }
    static void hints(Set<String> keys,String title,String artist){
        if(!artist.isEmpty()&&title.length()>=7&&artist.length()>=6)
            keys.add("a:full-title:"+norm(title));
        Set<String> credits=new HashSet<>();
        structured(artist,credits);extract(title,credits);
        String identity=repaired(artist,title);
        if(!identity.equals(norm(artist)+" "+norm(title))){
            String[] words=identity.split(" ");
            keys.add("a:ner:"+words[0]+" "+words[1]);
        }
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
