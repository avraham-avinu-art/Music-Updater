package com.musicupdater.app;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/** Download opaque archives as files. Never extract, execute, or treat as audio. */
final class CompressedFile {
    private CompressedFile() {}
    private static final String[][] TYPES = {
        {".tar.gz","application/gzip","gz"}, {".tar.bz2","application/x-bzip2","bz2"},
        {".tar.xz","application/x-xz","xz"}, {".tar.zst","application/zstd","zst"},
        {".tar.lzma","application/x-lzma","lzma"}, {".tgz","application/gzip","gz"},
        {".tbz2","application/x-bzip2","bz2"}, {".tbz","application/x-bzip2","bz2"},
        {".txz","application/x-xz","xz"}, {".tzst","application/zstd","zst"},
        {".zip","application/zip","zip"}, {".rar","application/vnd.rar","rar"},
        {".7z","application/x-7z-compressed","7z"}, {".gz","application/gzip","gz"},
        {".bz2","application/x-bzip2","bz2"}, {".xz","application/x-xz","xz"},
        {".zst","application/zstd","zst"}, {".tar","application/x-tar","tar"},
        {".cab","application/vnd.ms-cab-compressed","cab"}, {".arj","application/x-arj","arj"},
        {".lzma","application/x-lzma","lzma"}, {".lz4","application/x-lz4","lz4"},
        {".Z","application/x-compress","Z"}
    };
    private static final java.util.regex.Pattern NON_ARCHIVE=java.util.regex.Pattern.compile(".*\\.(apk|apks|xapk|jar|exe|msi|dll|docx|xlsx|pptx|pdf)$");
    private static final java.util.regex.Pattern QUERY=java.util.regex.Pattern.compile("[?#]");
    private static String path(String value) {
        if(value==null)return "";
        try {
            if(value.contains("://")) value=new java.net.URI(value).getPath();
            if(value==null)return "";
            return java.net.URLDecoder.decode(QUERY.split(value,2)[0].replace("+","%2B"),"UTF-8").trim().toLowerCase(Locale.ROOT);
        } catch(Exception bad){return "";}
    }
    private static String mime(String value){
        String m=value==null?"":value.split(";",2)[0].trim().toLowerCase(Locale.ROOT);
        if(m.equals("application/x-zip-compressed")||m.equals("application/x-zip"))return "application/zip";
        if(m.equals("application/x-rar-compressed")||m.equals("application/x-rar"))return "application/vnd.rar";
        if(m.equals("application/x-gzip"))return "application/gzip";
        if(m.equals("application/x-zstd"))return "application/zstd";
        return m;
    }
    private static String[] type(String name,String mime) {
        String n=path(name), m=mime(mime);
        if(NON_ARCHIVE.matcher(n).matches()||m.startsWith("video/"))return null;
        for(String[] t:TYPES)if(n.endsWith(t[0].toLowerCase(Locale.ROOT)))return t;
        if(m.equals("application/octet-stream")||m.isEmpty())return null;
        for(String[] t:TYPES)if(t[1].equals(m)&&t[0].equalsIgnoreCase("."+t[2]))return t;
        return null;
    }
    static boolean is(String name,String mime){return type(name,mime)!=null;}
    static boolean is(Song s){return is(s.fileName,s.mime)||is(s.url,s.mime)||is(s.title,s.mime);}
    static String extension(String name,String mime){String[] t=type(name,mime);return t==null?"":t[0];}
    static String guessedMime(String name,String mime){String[] t=type(name,mime);return t==null?"":t[1];}
    static String strip(String name){String ext=extension(name,"");return ext.isEmpty()?name:name.substring(0,name.length()-ext.length()).trim();}
    private static boolean starts(byte[] b,int offset,int... prefix) {
        if(b.length<offset+prefix.length)return false;
        for(int i=0;i<prefix.length;i++)if((b[offset+i]&255)!=prefix[i])return false;
        return true;
    }
    private static String signature(byte[] b){
        if(starts(b,0,80,75,3,4)||starts(b,0,80,75,5,6)||starts(b,0,80,75,7,8))return "zip";
        if(starts(b,0,82,97,114,33,26,7))return "rar";
        if(starts(b,0,55,122,188,175,39,28))return "7z";
        if(starts(b,0,31,139,8))return "gz";
        if(starts(b,0,66,90,104))return "bz2";
        if(starts(b,0,253,55,122,88,90,0))return "xz";
        if(starts(b,0,40,181,47,253))return "zst";
        if(starts(b,0,77,83,67,70))return "cab";
        if(starts(b,0,96,234))return "arj";
        if(starts(b,0,4,34,77,24))return "lz4";
        if(starts(b,0,31,157))return "Z";
        if(starts(b,257,117,115,116,97,114))return "tar";
        // Legacy LZMA-alone header: properties + valid little-endian dictionary size.
        if(b.length>=13&&(b[0]&255)<225){
            long dictionary=(b[1]&255L)|((b[2]&255L)<<8)|((b[3]&255L)<<16)|((b[4]&255L)<<24);
            if(dictionary>=4096&&dictionary<=1073741824L&&((dictionary&(dictionary-1))==0||((dictionary/3)*3==dictionary&&((dictionary/3)&(dictionary/3-1))==0)))return "lzma";
        }
        return "";
    }
    static AudioHasher.Hashes hash(InputStream input,String name,String declaredMime,BooleanSupplier cancelled) throws Exception {
        String[] expected=type(name,declaredMime);
        if(expected==null)throw new UserMessage.Technical("media_type",AppText.audio_content_validate_3);
        byte[] prefix=new byte[512];int total=0;
        while(total<prefix.length){if(cancelled.getAsBoolean())throw new InterruptedException();int n=input.read(prefix,total,prefix.length-total);if(n<0)break;if(n>0)total+=n;}
        byte[] actual=java.util.Arrays.copyOf(prefix,total);
        if(!expected[2].equals(signature(actual)))throw new UserMessage.Technical("media_type",AppText.audio_content_validate_3);
        AudioHasher.Hashes result=AudioHasher.hashStream(new SequenceInputStream(new ByteArrayInputStream(actual),input),cancelled);
        result.mime=expected[1];result.extension=expected[0];return result;
    }
    static AudioHasher.Hashes hash(File file,Song song,BooleanSupplier cancelled) throws Exception {
        String name=is(song.fileName,"")?song.fileName:is(song.url,"")?song.url:song.title;
        try(InputStream in=new FileInputStream(file)){return hash(in,name,song.mime,cancelled);}
    }
}
