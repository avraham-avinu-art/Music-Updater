package com.musicupdater.app;

import java.util.LinkedHashSet;
import java.util.Set;

/** Shared exact-word and common spelling rules for prepared catalog documents. */
class PreparedSearch {
    private final Term[] terms;

    PreparedSearch(String normalized) {
        String[] words=normalized.split(" +");
        terms=new Term[words.length];
        for(int index=0;index<words.length;index++){
            String word=words[index];
            Set<String> forms=new LinkedHashSet<>();
            forms.add(word);
            // One internal mater lectionis in a full Hebrew word. Never
            // join neighbouring words or delete consonants to force a hit.
            if(word.matches("[א-ת]{4,}")){
                for(int i=1;i<word.length();i++){
                    String left=word.substring(0,i),right=word.substring(i);
                    if(word.length()>4&&"וי".indexOf(word.charAt(i))>=0)
                        forms.add(left+right.substring(1));
                    forms.add(left+"ו"+right);
                    forms.add(left+"י"+right);
                }
            }
            if(word.endsWith("מוזיקה"))forms.add(word.replace("מוזיקה","מוסיקה"));
            if(word.endsWith("מוסיקה"))forms.add(word.replace("מוסיקה","מוזיקה"));
            terms[index]=new Term(forms);
        }
    }
    boolean matchesDocument(String text){
        for(Term term:terms)if(!term.matches(text))return false;
        return true;
    }

    // SQL is only a candidate filter. Require proof that each spelling
    // contains at least one bound literal, including future aliases.
    String[] requiredFragments(){
        String[] exact=null,split=null;
        for(Term term:terms){
            String word=term.forms[0];
            if(word.length()<2)continue;
            if(term.forms.length==1){
                if(exact==null||word.length()>exact[0].length())exact=new String[]{word};
                continue;
            }
            if(word.length()<4 || (split!=null && word.length()<=split[0].length()+split[1].length()))continue;
            int cut=word.length()/2;
            if(Character.isLowSurrogate(word.charAt(cut)))continue;
            String left=word.substring(0,cut),right=word.substring(cut);
            boolean covers=true;
            for(String form:term.forms){
                if(!form.contains(left)&&!form.contains(right)){covers=false;break;}
            }
            if(covers)split=new String[]{left,right};
        }
        return exact!=null?exact:split!=null?split:new String[0];
    }

    private static final class Term {
        final String[] forms;
        final char initial;
        final boolean sharedInitial;

        Term(Set<String> variants){
            forms=variants.toArray(new String[0]);
            initial=forms[0].charAt(0);
            boolean shared=forms.length>1;
            for(String form:forms)if(form.charAt(0)!=initial)shared=false;
            sharedInitial=shared;
        }

        boolean matches(String text){
            if(sharedInitial)return matchesVariants(text);
            for(String form:forms){
                for(int at=text.indexOf(form);at>=0;at=text.indexOf(form,at+1)){
                    int end=at+form.length();
                    if((at==0||text.charAt(at-1)<=' ')&&(end==text.length()||text.charAt(end)<=' '))return true;
                }
            }
            return false;
        }

        private boolean matchesVariants(String text){
            // All current spelling alternatives keep their initial letter.
            // Visit each candidate word once, without splitting the document.
            for(int at=text.indexOf(initial);at>=0;at=text.indexOf(initial,at+1)){
                if(at>0 && text.charAt(at-1)>' ')continue;
                int end=at+1;
                while(end<text.length() && text.charAt(end)>' ')end++;
                for(String form:forms)
                    if(form.length()==end-at && text.startsWith(form,at))return true;
                at=end-1;
            }
            return false;
        }
    }
}
