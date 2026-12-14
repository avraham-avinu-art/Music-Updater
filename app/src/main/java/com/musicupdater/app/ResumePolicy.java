package com.musicupdater.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Resume requires an exact, strong HTTP representation validator. An old
 * publication date, a file name, a weak ETag or Accept-Ranges is not proof. */
final class ResumePolicy {
    static final long MAX_FILE=1024L*1024*1024;
    private static final Pattern RANGE=Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");
    private ResumePolicy(){}
    static boolean identityEncoding(String value){return value==null||value.trim().isEmpty()||"identity".equalsIgnoreCase(value.trim());}
    static boolean strongTag(String tag){
        if(tag==null||tag.length()<3||tag.length()>512||tag.charAt(0)!='"'||tag.charAt(tag.length()-1)!='"')return false;
        for(int i=1;i<tag.length()-1;i++){
            char c=tag.charAt(i);
            if(c!=0x21&&(c<0x23||c>0x7e))return false;
        }
        return true;
    }
    static MessageDigest digest(){
        try{return MessageDigest.getInstance("SHA-256");}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    static String digestString(String value){
        byte[] bytes=digest().digest(value.getBytes(StandardCharsets.UTF_8));StringBuilder out=new StringBuilder(64);
        for(byte b:bytes){out.append("0123456789abcdef".charAt((b&255)>>>4));out.append("0123456789abcdef".charAt(b&15));}
        return out.toString();
    }
    static final class Validator {
        final String resource,tag;
        final long total;
        Validator(String resource,String tag,long total){this.resource=resource;this.tag=tag;this.total=total;}
        boolean valid(){return resource!=null&&resource.matches("[0-9a-f]{64}")&&strongTag(tag)&&total>0&&total<=MAX_FILE;}
        boolean accepts(long prefix,int status,String finalUrl,String etag,String encoding,String range,long length){
            if(!valid()||prefix<=0||prefix>=total||status!=206||finalUrl==null
                    ||!resource.equals(digestString(finalUrl))||!tag.equals(etag)||!identityEncoding(encoding)
                    ||length!=total-prefix||range==null)return false;
            Matcher m=RANGE.matcher(range.trim());
            if(!m.matches())return false;
            try{return Long.parseLong(m.group(1))==prefix&&Long.parseLong(m.group(2))==total-1
                    &&Long.parseLong(m.group(3))==total;}
            catch(NumberFormatException invalid){return false;}
        }
    }
    static Validator fromFull(int status,String finalUrl,String etag,String encoding,long total){
        if(status!=200||finalUrl==null||!identityEncoding(encoding)||!strongTag(etag)||total<=0||total>MAX_FILE)return null;
        return new Validator(digestString(finalUrl),etag,total);
    }
}
