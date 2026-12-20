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
    private static final Set<String> abbreviations=new HashSet<>();
    static {
        for(String raw:SingerLexicon.NAMES)register(raw,raw);
        names.remove(norm("גדולי הזמר"));
        names.remove(norm("ילד הפלא"));
        for(String[] forms:CatalogData.SPELLINGS)
            for(String spelling:forms)register(spelling,forms[0]);
        for(String[] forms:CatalogData.INITIALS)for(int i=1;i<forms.length;i++){
            String initials=norm(forms[i]).replace(" ","");
            abbreviations.add(initials);
            fullFields.put(initials,norm(forms[0]));
        }
        for(String[] forms:CatalogData.FORMS){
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
        return normal.contains(" ")&&normal.length()>=6||abbreviations.contains(normal.replace(" ",""));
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
    private static final Pattern DECORATION=Pattern.compile("^(?:בדואט(?: מיוחד)?|שואלימ|שרימ|מבצעימ|מחדשימ) | (?:גרסה אקוסטית|אקוסטי)$");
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
        String a=norm(artist),t=norm(title).replaceFirst(" (?:חזנות|חסידי|מזרחי|אנגלית|אידיש)$","");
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
    private static boolean medleyTranslation(String hebrew,String latin){
        if(!hebrew.startsWith("מחרוזת ")||!latin.endsWith(" medley"))return false;
        return MusicIdentity.sameRomanization(hebrew.substring(7),latin.substring(0,latin.length()-7));
    }
    private static boolean gloss(String base,String full){
        if(base.length()<3||base.contains(" ")||!full.startsWith(base+" "))return false;
        String tail=full.substring(base.length()+1);
        return tail.length()>=3&&!tail.contains(" ")&&(tail.startsWith("וו")||tail.contains("יי"));
    }
    static boolean contextual(Song a,Song b,boolean close,boolean dated,boolean liveCaption){
        boolean tight=close&&Math.abs(a.matchingDuration()-b.matchingDuration())<=1000;
        Label x=new Label(a),y=new Label(b);
        Set<String> shared=new HashSet<>(x.credits);
        shared.retainAll(y.credits);
        if(shared.isEmpty()){
            return (close||a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<10000)&&!liveCaption&&!norm(a.artist).equals(norm(b.artist))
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
                    &&!(a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<=Math.max(a.matchingDuration(),b.matchingDuration())/10))return false;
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
                &&a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<=20000){
            Set<String> words=new HashSet<>(Arrays.asList(norm(a.artist).split(" ")));
            words.retainAll(Arrays.asList(norm(b.artist).split(" ")));
            if(words.size()>=3)return true;
        }
        if(tight&&a.matchingDuration()>=600000&&a.matchingDuration()==b.matchingDuration()
                &&(norm(a.artist+" "+a.title).contains("מקהלת "+ty)
                ||norm(b.artist+" "+b.title).contains("מקהלת "+tx))
                &&Math.min(x.credits.size(),y.credits.size())>=2)return true;
        if(!close&&!dated&&!(a.matchingDuration()>0&&b.matchingDuration()>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<=10000))return false;
        if(!tight&&(Collections.disjoint(shared,x.structured)||Collections.disjoint(shared,y.structured)))return false;
        if(Collections.disjoint(x.structured,y.structured)
                &&(!x.structured.isEmpty()&&!y.structured.isEmpty()||!tight))return false;
        if(close||dated){x.sections();y.sections();}
        Set<String> left=variants(x,b.artist),right=variants(y,a.artist);
        for(String l:left)for(String r:right){
            if(l.length()<3||r.length()<3)continue;
            if(close&&shared.size()>=2&&(medleyTranslation(l,r)||medleyTranslation(r,l)))return true;
            if(tight&&(gloss(l,r)||gloss(r,l))&&!Collections.disjoint(x.structured,y.structured))return true;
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

    // Parse again from the original fields. A provider may have left the
    // performer, track number, format and publicity in the display title.
    private static final Pattern CONTEXT=Pattern.compile("(?iu)(?<!\\S)(?:מתוכ|לזכר|לכבוד|בקמפיינ|מהאלבומ|גרסת|בגרסת|פרויקט|מופע השקה|קליפ רשמי|בביצוע|בסינגל|בקליפ|בדואט|משחרר|מגיש|מארח|מחדש|הדואט|החדש|המחודש|שירי|שירימ|להיטי|מלהיטי|להיטימ|מקורי|חסידי|מזרחי|פאנק|אנגלית|אידיש|ווקאלי|ווקלי|וואקלי|לייב|live|official|video|audio|version|kbps|amp)(?!\\S)");
    private static final Pattern TRAILING=Pattern.compile("(?iu)(?:[.]\\d{3}|_\\d{1,2}|\\s+\\(\\d{1,2}\\)|\\s+\\d{2,3}\\s*kbps)$");
    private static final Pattern CREDIT_SPLIT=Pattern.compile("(?iu)\\s*(?:[,;&+|/]|\\bfeat\\.?|\\bft\\.?)\\s*|\\s+(?:עמ|עם|ו)\\s+");
    private static String stem(String s){
        return s.replaceAll("(?<![א-ת])[וה](?=[א-ת]{3})","").replaceAll("(?<=[א-ת])[יו](?=[א-ת])","").replace(" ","");
    }
    static String rawTitle(String input){
        String t=RecordingText.filename(input).trim();
        t=t.replaceAll("(?iu)\\s*[(]מתוך [^)]*[)]"," ").replaceAll("(?iu)\\s*[(]mp3[^)]*[)]"," ");
        return TRAILING.matcher(t.trim()).replaceFirst("");
    }
    private static final Pattern SHARED_FAMILY=Pattern.compile("^([א-ת]{2,}) +(?:& *|ו)([א-ת]{2,}) +([א-ת]{3,})$");
    private static Set<String> performers(String artist,String title){
        Set<String> people=new HashSet<>();
        structured(artist,people);
        Set<String> embedded=new HashSet<>();
        extract(title,embedded);
        for(String name:embedded)if(names.containsKey(name)||norm(title).length()>name.length()+4)people.add(name);
        java.util.regex.Matcher family=SHARED_FAMILY.matcher(artist);
        if(family.matches())people.add(norm(family.group(1)+" "+family.group(3)));
        for(String part:CREDIT_SPLIT.split(artist)){
            String a=norm(part).replaceFirst("^להקת ","");
            if(a.length()>=3&&!ROLE.matcher(a).matches()&&!MusicIdentity.websiteCredit(a))people.add(a);
        }
        return people;
    }
    private static String core(String text,Set<String> people){
        String t=" "+TRACK.matcher(norm(rawTitle(text))).replaceFirst("")+" ";
        List<String> ordered=new ArrayList<>(people);
        ordered.sort((a,b)->Integer.compare(b.length(),a.length()));
        for(String name:ordered){
            t=t.replace(" "+name+" "," ").replace(" ו"+name+" "," ").replace(" "+name+" "," ");
        }
        String original=t;
        t=CONTEXT.matcher(t).replaceAll(" ");
        if(t.trim().isEmpty())t=original;
        return norm(t).replaceFirst("^(?:את |של |הזמר |מחדש את )","").trim();
    }
    static void coreHints(Set<String> keys,String title,String artist,boolean artistIndex){
        Set<String> people=performers(artist,title);
        String basic=core(title,people);
        String key=stem(basic);
        if(artistIndex){
            if(key.length()>=5)keys.add("a:subject:"+key);
            if(key.length()>=5&&basic.startsWith("מחרוזת "))keys.add("a:subject:"+stem(basic.substring(7)));
            for(String person:people)if(person.length()>=3)keys.add("a:stem:"+stem(person));
        }else{
            if(!key.isEmpty())keys.add("t:subject:"+key);
            if(basic.length()>=3&&basic.length()<=32){
                String last=basic.substring(basic.lastIndexOf(' ')+1);
                MusicIdentity.addEndingHints(keys,last);
            }
            for(String token:basic.split(" "))if(token.length()>=3)keys.add("t:word:"+stem(token));
        }
    }
    private static boolean includes(String text,String part){
        return (" "+text+" ").contains(" "+part+" ");
    }
    static boolean repeatedCredit(Song a,Song b){
        if(!equivalent(a.artist,b.artist))return false;
        Set<String> people=performers(a.artist,a.title);
        people.addAll(performers(b.artist,b.title));
        String l=core(a.title,people),r=core(b.title,people);
        return l.length()>=4&&l.equals(r)&&!l.matches(".*[0-9].*")
                &&(!norm(a.title).equals(l)||!norm(b.title).equals(l));
    }
    static boolean supportedText(Song a,Song b,boolean time,boolean date,boolean omitted){
        Set<String> x=performers(a.artist,a.title),y=performers(b.artist,b.title);
        Set<String> people=new HashSet<>(x);people.addAll(y);
        if(x.isEmpty()||y.isEmpty())return false;
        String ax=norm(a.artist),ay=norm(b.artist);
        String tx=norm(rawTitle(a.title)),ty=norm(rawTitle(b.title));
        if(tx.contains("תקציר האלבומ")!=ty.contains("תקציר האלבומ")&&!date)return false;
        // If only the release date corroborates the title, an embedded mention
        // of another singer is insufficient without a shared performer.
        if(date&&!time&&!ax.equals(ay)&&!includes(ax,ay)&&!includes(ay,ax)
                &&Collections.disjoint(performers(a.artist,""),performers(b.artist,"")))return false;
        boolean same=norm(a.artist).equals(norm(b.artist))||equivalent(a.artist,b.artist);
        boolean shared=same||!Collections.disjoint(x,y)||includes(ax,ay)||includes(ay,ax)
                ||includes(tx,ay)||includes(ty,ax);
        boolean tight=time&&Math.abs(a.matchingDuration()-b.matchingDuration())<=1000;
        if(tight&&ax.length()>4&&ay.length()>4&&nearWord(stem(ax),stem(ay)))shared=true;
        if(!shared)for(String p:x)for(String q:y)if(p.length()>=4&&(stem(p).equals(stem(q))
                ||p.length()>=7&&p.replace("ע","").equals(q.replace("ע",""))))shared=true;
        String l=core(a.title,people),r=core(b.title,people);
        if(l.isEmpty()||r.isEmpty()){
            if(!shared||!tight)return false;
            String base=tx.length()<ty.length()?tx:ty,more=tx.length()<ty.length()?ty:tx;
            return base.length()>=4&&includes(more,base);
        }
        String shortText=l.length()<=r.length()?l:r,longText=l.length()<=r.length()?r:l;
        String brief=stem(shortText),full=stem(longText);
        // An identical cloud modification timestamp can belong to a bulk import.
        // Do not let it alone bridge a generic caption or a partial title.
        if(!time&&a.date==b.date&&"drive-modified".equals(a.dateKind)&&"drive-modified".equals(b.dateKind)
                &&(!brief.equals(full)||brief.equals("מחרוזת")||omitted))return false;
        if(!tight&&shortText.equals("מחרוזת")&&!l.equals(r))return false;
        if(!shared){
            if(!tight||!date||brief.length()<5||!includes(longText,shortText))return false;
            return shortText.contains(" ")&&(tx.contains(ty)||ty.contains(tx))
                    &&(commonWords(ax,ay)>0||commonWords(ax,ty)>0||commonWords(ay,tx)>0)
                    ||a.matchingDuration()>=600000&&Math.abs(a.matchingDuration()-b.matchingDuration())<100
                    &&longText.equals("מחרוזת "+shortText);
        }
        if(tight&&Math.abs(a.matchingDuration()-b.matchingDuration())<=300&&l.split(" ")[0].length()>=5
                &&l.split(" ")[0].equals(r.split(" ")[0])&&(a.title.contains("(")||b.title.contains("(")))return true;
        if(time&&l.contains("מחרוזת")&&r.contains("מחרוזת")&&Math.min(a.matchingDuration(),b.matchingDuration())>600000
                &&FOREIGN.matcher(l).find()!=FOREIGN.matcher(r).find()
                &&x.size()>=2&&y.size()>=2&&commonCredits(x,y)>=2)return true;
        if(time&&(date||l.contains("מחרוזת")||r.contains("מחרוזת"))&&commonWords(l,r)>0&&commonCredits(x,y)>=2&&Math.abs(a.matchingDuration()-b.matchingDuration())<=4000)return true;
        if(!omitted&&time&&Math.abs(a.matchingDuration()-b.matchingDuration())<=5000
                &&(MusicIdentity.alignedEnding(l,r)||MusicIdentity.alignedEnding(r,l)))return true;
        if(tight&&date&&shared&&distinctiveOverlap(tx,ty,ax,ay)
                &&(tx.contains("רמיקס")&&ty.contains("רמיקס")||FOREIGN.matcher(tx).find()&&FOREIGN.matcher(ty).find()))return true;
        if(tight&&date&&!omitted&&(parallelLanguages(l,r)||parallelLanguages(r,l)))return true;
        if(tight&&(same||ax.startsWith("להקת ")||ay.startsWith("להקת "))&&(MusicIdentity.sameRomanization(l,r.substring(r.lastIndexOf(' ')+1))
                ||MusicIdentity.sameRomanization(r,l.substring(l.lastIndexOf(' ')+1))))return true;
        if(tight&&a.matchingDuration()==b.matchingDuration()&&brief.length()>=4&&!brief.equals(full)&&full.contains(brief)&&shared)return true;
        if(tight&&shared&&a.matchingDuration()>600000&&Math.abs(a.matchingDuration()-b.matchingDuration())<=100
                &&(tx.contains("מיקס")&&ty.contains("מחרוזת")||ty.contains("מיקס")&&tx.contains("מחרוזת")))return true;
        if(tight&&date&&distinctiveOverlap(l,r,ax,ay)&&!brief.equals(full)&&!shortText.startsWith("שיר ")
                &&!l.contains("אחוז")&&!r.contains("אחוז")&&(l.length()!=r.length()||commonWords(l,r)>1))return true;
        if(tight&&date&&((a.title.endsWith("..")&&ty.startsWith(tx))||(b.title.endsWith("..")&&tx.startsWith(ty)))&&same)return true;
        if(tight&&date&&same&&tx.contains(ax)&&ty.contains(ax)&&x.size()>=2&&y.size()>=2
                &&(tx.startsWith("הדואט ")||ty.startsWith("הדואט ")))return true;
        if(tight&&date&&shared&&brief.equals("מחרוזת")&&full.startsWith("מחרוזת"))return true;

        if(brief.equals(full)&&brief.length()>=2){
            if(shared&&time&&HEBREW.matcher(shortText).find()&&shortText.split(" ").length>=3)return true;
            if(tight&&Math.abs(a.matchingDuration()-b.matchingDuration())<300&&shared&&shortText.length()>=4
                    &&(!a.artist.contains("&")||!b.artist.contains("&")))return true;
            if(!same&&!date&&!(tight&&shortText.contains(" ")&&(!a.artist.contains("&")||!b.artist.contains("&")))&&!ax.contains(ay)&&!ay.contains(ax)&&x.size()>1&&y.size()>1&&!x.containsAll(y)&&!y.containsAll(x)
                    &&!norm(a.artist).contains(norm(b.artist))&&!norm(b.artist).contains(norm(a.artist)))return false;
            return true;
        }
        if(omitted&&!tight&&!date&&!shortText.contains(" "))return false;
        if(time&&same&&brief.length()>=4&&longText.startsWith(shortText+" "+shortText+" "))return true;
        if(brief.length()>=2&&includes(longText,shortText)
                &&(tight||date||shortText.contains(" ")))return true;
        if(brief.length()>=3&&(tight||date)&&full.contains(brief))return true;
        if(tight&&date&&shortText.length()>=2&&includes(longText,"ה"+shortText))return true;
        if(time&&commonWords(l,r)>=2&&(shortText.split(" ").length!=longText.split(" ").length
                ||l.contains("מחרוזת")&&r.contains("מחרוזת")))return true;
        if(tight&&l.replace("ו","").equals(r.replace("ו",""))&&brief.length()>=4)return true;
        if(time&&shared&&date&&(l.startsWith("דער ")!=r.startsWith("דער "))
                &&stem(l.replaceFirst("^(די|דער) ","").replace("ער ","ע ")).equals(stem(r.replaceFirst("^(די|דער) ","").replace("ער ","ע "))))return true;
        if(tight&&same&&brief.length()>=3&&nearWord(brief,full)&&!shortText.contains("אחוז"))return true;
        if(time&&date&&shared&&commonWords(l,r)>0&&Math.abs(a.matchingDuration()-b.matchingDuration())<=3000
                &&(l.contains("מחרוזת")||r.contains("מחרוזת")))return true;
        if(tight&&same&&l.split(" ").length>=3&&r.split(" ").length>=3
                &&(l.startsWith(r.substring(0,r.indexOf(' ',r.indexOf(' ')+1))+" ")
                ||r.startsWith(l.substring(0,l.indexOf(' ',l.indexOf(' ')+1))+" "))
                &&Math.min(l.length(),r.length())*2<Math.max(l.length(),r.length()))return true;
        if(tight&&shortText.length()>=4&&full.length()>=4&&shared
                &&(brief.endsWith("ה")||brief.endsWith("ע")||full.endsWith("ה")||full.endsWith("ע"))
                &&nearWord(brief,full.substring(Math.max(0,full.length()-brief.length()))))return true;
        if(tight&&brief.length()>=5&&full.length()>=5&&shared){
            String v=brief.replace("ה","").replace("ע",""),w=full.replace("ה","").replace("ע","");
            if(v.length()>=5&&w.length()>=5&&(v.endsWith(w)||w.endsWith(v)))return true;
        }
        if(time&&brief.length()>=4&&brief.replace('ק','ה').equals(full.replace('ק','ה')))return true;
        if(tight&&brief.length()>=4&&!l.contains("אחוז")&&nearWord(brief,full))return true;
        if(brief.length()>=5&&time&&date&&nearWord(brief,full))return true;
        return false;
    }
    private static boolean distinctiveOverlap(String l,String r,String ax,String ay){
        Set<String> words=new HashSet<>();
        for(String token:l.split(" "))if(token.length()>=3&&!token.equals("מחרוזת"))words.add(stem(token));
        for(String token:(ax+" "+ay).split(" "))words.remove(stem(token));
        for(String token:r.split(" "))if(words.contains(stem(token)))return true;
        return false;
    }
    private static int commonCredits(Set<String> a,Set<String> b){
        Set<String> common=new HashSet<>(a);
        common.retainAll(b);
        for(String name:a)if(!common.contains(name)&&name.length()>=6){
            for(String alias:b)if(stem(name).equals(stem(alias))||equivalent(name,alias)
                        ||name.contains(" ")&&alias.contains(" ")&&name.split(" ")[0].equals(alias.split(" ")[0])
                        &&name.replaceAll("[יוע]","").equals(alias.replaceAll("[יוע]",""))){
                common.add(name);break;
            }
        }
        return common.size();
    }
    private static int commonWords(String a,String b){
        Set<String> distinct=new HashSet<>();
        for(String t:a.split(" "))if(t.length()>=2&&!t.equals("מחרוזת"))distinct.add(stem(t));
        int count=0;
        for(String t:b.split(" "))if(distinct.remove(stem(t)))count++;
        return count;
    }
    private static boolean hasOverlap(String a,String b){return commonWords(a,b)>0;}
    private static boolean nearWord(String a,String b){
        if(Math.abs(a.length()-b.length())>1)return false;
        if(a.length()>b.length())return nearWord(b,a);
        int i=0;while(i<a.length()&&a.charAt(i)==b.charAt(i))i++;
        return i==a.length()||a.substring(i+(a.length()==b.length()?1:0)).equals(b.substring(i+1));
    }
    static void titleHints(Set<String> keys,String title,String artist){
        coreHints(keys,title,artist,false);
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
        if(t.contains("מחרוזת ")||t.contains(" medley"))keys.add("t:medley");
    }
    // Field-independent evidence. Never change the text shown to the user.
    private static final Pattern PROMOTIONAL=Pattern.compile(
            "(?iu)(?<!\\S)(?:בסינגל|סינגל|חדש|החדש|מרגש|בכורה|מגיש|משיק|משחרר|בביצוע|בדואט|הזמר|הרשמי|הקליפ|קליפ|official|video|lyrics|feat|ft)(?!\\S)");
    private static final Pattern SERIES=Pattern.compile(".* [0-9]{1,2}$");
    private static String skeleton(String text){
        return text.replaceAll("(?<=[א-ת])[אעוי](?=[א-ת])","").replace(" ","");
    }
    private static void creditHints(Set<String> keys,String artist){
        for(String name:CatalogDuplicateMatch.names(artist)){
            String key=skeleton(name);
            if(name.contains(" ")&&key.length()>=5)keys.add("a:phonetic:"+key);
        }
    }
    private static final class Identity {
        final Set<String> people=new HashSet<>(),songs=new HashSet<>();
        Identity(Song song){
            for(String name:CatalogDuplicateMatch.names(song.artist)){
                if(name.contains(" ")&&name.length()>=5)people.add(name);
            }
            structured(song.artist,people);
            String raw=RecordingText.withoutCopy(RecordingText.filename(song.title));
            String[] parts=SECTION.split(raw,5);
            for(String part:parts)extract(part,people);
            for(int i=0;i<parts.length;i++){
                String part=parts[i];
                if(MusicIdentity.websiteCredit(part))continue;
                String core=TRACK.matcher(extract(part,people)).replaceFirst("");
                if(parts.length>1&&SERIES.matcher(core).matches())continue;
                core=" "+core+" ";
                for(String name:people)core=core.replace(" "+name+" "," ").replace(" ו"+name+" "," ");
                core=MusicIdentity.normalize(PROMOTIONAL.matcher(core).replaceAll(" "));
                core=core.replaceFirst("^(?:מחרוזת|שיר|עמ|ודואט) +","").replaceFirst(" ה$"," השמ");
                if(core.length()>=3&&MusicIdentity.nonGenericTitle(core)&&!STYLE.matcher(core).matches()
                        &&!ROLE.matcher(core).matches()&&!core.matches("[0-9 ]+"))songs.add(core);
            }
        }
    }
    // A number attached to an album label is distinct from a track edition.
    private static boolean seriesLabel(String raw){
        String[] parts=SECTION.split(raw,3);
        if(parts.length!=2)return false;
        for(String part:parts)if(SERIES.matcher(norm(part)).matches()&&norm(part).split(" ").length>=3)return true;
        return false;
    }
    // A numbered series label can appear before or after a track. Once the
    // same label occurs on both records, compare only the remaining words.
    static boolean conflictingSeries(String left,String right){
        if(left.equals(right)||!containsDigit(left)||!containsDigit(right))return false;
        String[] a=SECTION.split(left,5),b=SECTION.split(right,5);
        if(a.length<2||b.length<2)return false;
        for(String part:a){
            String series=norm(part);
            if(!SERIES.matcher(series).matches()||series.split(" ").length<3)continue;
            for(String other:b)if(series.equals(norm(other))){
                String x=norm(left).replace(series,"").trim(),y=norm(right).replace(series,"").trim();
                if(x.length()<3||y.length()<3||skeleton(x).equals(skeleton(y)))return false;
                for(String word:x.split(" "))if(word.length()>=3&&(" "+y+" ").contains(" "+word+" "))return false;
                return true;
            }
        }
        return false;
    }
    private static boolean containsDigit(String s){
        for(int i=0;i<s.length();i++)if(Character.isDigit(s.charAt(i)))return true;
        return false;
    }
    static boolean supported(Song a,Song b,boolean recent,long delta,boolean sameNumbers){
        boolean bytes=a.size>0&&a.size==b.size;
        if(!sameNumbers&&(!(bytes&&delta<=1000||recent&&delta<=500)
                ||seriesLabel(a.title)==seriesLabel(b.title)))return false;
        if(!recent&&delta>=10000||a.title.contains("תקציר")!=b.title.contains("תקציר"))return false;
        if(delta>=10000&&!a.artist.equals(b.artist)&&!norm(a.title).equals(norm(b.title)))return false;
        if(a.title.equals(b.title)&&!a.artist.equals(b.artist)&&!recent&&!bytes)return false;
        List<String> ac=CatalogDuplicateMatch.names(a.artist),bc=CatalogDuplicateMatch.names(b.artist);
        if(Collections.disjoint(ac,bc)&&(!recent&&!bytes||delta>=10000))return false;
        if(ac.size()>1&&bc.size()>1&&!recent&&!ac.containsAll(bc)&&!bc.containsAll(ac))return false;
        if(SECTION.matcher(a.title).find()&&SECTION.matcher(b.title).find()
                &&!norm(a.title).equals(norm(b.title))&&!bytes)return false;
        Identity x=new Identity(a),y=new Identity(b);
        if(x.songs.size()>1&&y.songs.size()>1&&!x.songs.equals(y.songs))return false;
        boolean person=false,spelling=false;
        for(String l:x.people)for(String r:y.people){
            if(l.equals(r))person=true;
            else if(skeleton(l).length()>=5&&skeleton(l).equals(skeleton(r)))spelling=true;
        }
        if(!person&&!spelling)return false;
        if(delta>=10000&&(!person||x.people.size()>1&&y.people.size()>1
                &&!x.people.containsAll(y.people)&&!y.people.containsAll(x.people)))return false;
        for(String l:x.songs)for(String r:y.songs){
            String u=l.replace(" ",""),v=r.replace(" ","");
            if(u.length()<4||v.length()<4)continue;
            boolean literal=u.equals(v);
            boolean similar=skeleton(l).length()>=3&&skeleton(l).equals(skeleton(r))
                    ||Math.min(u.length(),v.length())>=5&&nearWord(u,v);
            if(!literal&&!similar)continue;
            if(!literal&&l.split(" ").length==r.split(" ").length&&l.contains(" ")
                    &&Collections.disjoint(java.util.Arrays.asList(l.split(" ")),java.util.Arrays.asList(r.split(" "))))continue;
            if(!literal&&!person&&!(bytes&&delta<=1000))continue;
            if(!literal&&(!sameNumbers||!bytes&&!recent))continue;
            if(!sameNumbers&&!literal)continue;
            if(literal&&person&&(recent||delta<10000))return true;
            if(bytes&&delta<=1000||recent&&delta<10000)return true;
        }
        return false;
    }
    static void hints(Set<String> keys,String title,String artist){
        creditHints(keys,artist);
        coreHints(keys,title,artist,true);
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
            text=text.replace("שיריו של ","שרימ ").replace("שיריה של ","שרימ ");
            if(text.endsWith(" live"))text=text.substring(0,text.length()-5);
            text=MusicIdentity.normalize(MusicIdentity.batchMatcher(EXTRA,text).replaceAll(" "));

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
        boolean tight=close&&Math.abs(a.matchingDuration()-b.matchingDuration())<=1000;
        boolean exactTime=!x.structured.isEmpty()&&!y.structured.isEmpty()&&!a.title.equals(b.title)&&tight&&a.matchingDuration()==b.matchingDuration()&&a.matchingDuration()>=600000;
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
                    &&Math.abs(a.matchingDuration()-b.matchingDuration())<=250&&MusicIdentity.nearTitleWords(l,r))return true;
            // Sparse and full spellings must retain the same consonants,
            // token boundaries and full performer set.
            if(x.credits.equals(y.credits)&&Math.min(left.length(),right.length())>=6
                    &&left.replace("י","").equals(right.replace("י",""))
                    &&left.replace("י","").length()>=4)return true;
            if(smaller>=4&&common.size()>=2&&a.matchingDuration()>=600000&&b.matchingDuration()>=600000
                    &&left.split(" ")[0].equals(right.split(" ")[0])&&left.split(" ")[0].length()>=5
                    &&l.size()<=2&&r.size()<=2&&trailingCredit(left)&&trailingCredit(right))return true;
            // Very long concert titles are often cut after the first guest's
            // first name or abbreviated to the opening words by a provider.
            if(common.size()>=2&&a.matchingDuration()>=480000&&b.matchingDuration()>=480000){
                String shortName=left.startsWith("מחרוזת ")?left.substring(7):left;
                String extended=right.startsWith("מחרוזת ")?right.substring(7):right;
                if(shortName.length()>extended.length()){String tmp=extended;extended=shortName;shortName=tmp;}
                if(shortName.length()>=4&&extended.startsWith(shortName+" ")
                        &&Math.abs(a.matchingDuration()-b.matchingDuration())<=100&&common.size()==smaller)return true;
            }
            if((common.size()>=2||smaller==1&&Math.min(a.matchingDuration(),b.matchingDuration())>=600000)&&Math.abs(l.size()-r.size())==1){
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
