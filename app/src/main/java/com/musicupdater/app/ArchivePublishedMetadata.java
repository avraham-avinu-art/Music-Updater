package com.musicupdater.app;

import java.net.URI;
import java.net.URLDecoder;
import java.math.BigDecimal;
import java.math.RoundingMode;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exact public Archive.org file metadata, not media bytes or an item-wide
 * size. The original URL's decoded filename must match exactly. */
final class ArchivePublishedMetadata {
    static final class Address {
        final String item,name,endpoint;
        final boolean compressed;
        Address(String item,String name,boolean compressed){
            this.item=item;this.name=name;this.compressed=compressed;
            endpoint="https://archive.org/metadata/"+item;
        }
    }
    private ArchivePublishedMetadata(){}
    static Address address(String url){
        try{
            URI u=new URI(url);
            if(!"https".equalsIgnoreCase(u.getScheme())||!"archive.org".equalsIgnoreCase(u.getHost())
                    ||u.getUserInfo()!=null||(u.getPort()!=-1&&u.getPort()!=443))return null;
            String raw=u.getRawPath();
            if(raw==null||!raw.startsWith("/download/"))return null;
            String[] path=raw.substring(10).split("/",2);
            if(path.length!=2||!path[0].matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,199}"))return null;
            String name=URLDecoder.decode(path[1].replace("+","%2B"),"UTF-8");
            if(name.isEmpty()||name.length()>1024||name.contains("\\")||name.contains("\u0000"))return null;
            for(String segment:name.split("/",-1))if(segment.isEmpty()||segment.equals(".")||segment.equals(".."))return null;
            boolean compressed=CompressedFile.is(name,"");
            if(!compressed&&!SourceRepository.isAudio(name,""))return null;
            return new Address(path[0],name,compressed);
        }catch(Exception malformed){return null;}
    }
    /** One bounded, compact inventory per scan scope, never retain the raw JSON.
     * Reuse a single published metadata response for all tracks in an album. */
    static final class Inventory {
        final String item;
        private final java.util.Map<String,NetClient.HeaderDetails> files;
        Inventory(String item,java.util.Map<String,NetClient.HeaderDetails> files){
            this.item=item;this.files=files;
        }
        NetClient.HeaderDetails details(Address address){
            if(address==null||!item.equals(address.item))return null;
            NetClient.HeaderDetails found=files.get(address.name);
            return found==null?new NetClient.HeaderDetails(0,0):found;
        }
    }
    static Inventory inventory(Address address,String json){
        if(address==null)return null;
        try{
            JSONObject root=new JSONObject(json),meta=root.optJSONObject("metadata");
            if(meta==null||!address.item.equals(meta.optString("identifier")))return null;
            JSONArray rows=root.optJSONArray("files");
            if(rows==null||rows.length()>1024)return null;
            java.util.Map<String,NetClient.HeaderDetails> results=new java.util.HashMap<>();
            int chars=0;
            for(int i=0;i<rows.length();i++){
                JSONObject file=rows.optJSONObject(i);
                if(file==null)continue;
                String name=file.optString("name");
                boolean compressed=CompressedFile.is(name,"");
                if(!compressed&&!SourceRepository.isAudio(name,""))continue;
                if(name.length()>1024||(chars+=name.length())>65536||results.size()>=512)return null;
                NetClient.HeaderDetails details=results.containsKey(name)?new NetClient.HeaderDetails(0,0):decodeFile(file,compressed);
                results.put(name,details);
            }
            return new Inventory(address.item,results);
        }catch(Exception invalid){return null;}
    }
    private static NetClient.HeaderDetails decodeFile(JSONObject exact,boolean compressed){
        NetClient.HeaderDetails absent=new NetClient.HeaderDetails(0,0);
        try{
            String rawSize=exact.optString("size","");
            long size=rawSize.matches("[0-9]{1,12}")?Long.parseLong(rawSize):0;
            if(size<=0||size>64L*1024*1024*1024)return absent;
            long duration=0;
            if(!compressed){
                String value=exact.optString("length","");
                if(value.matches("[0-9]{1,6}(?:\\.[0-9]{1,9})?")){
                    BigDecimal seconds=new BigDecimal(value);
                    if(seconds.signum()>0&&seconds.compareTo(BigDecimal.valueOf(86400))<=0)
                        duration=seconds.multiply(BigDecimal.valueOf(1000)).setScale(0,RoundingMode.HALF_UP).longValueExact();
                }else if(value.contains(":")){
                    duration=SourceRepository.sourceDuration(new JSONObject().put("duration",value));
                }
            }
            return new NetClient.HeaderDetails(size,duration);
        }catch(Exception invalid){return absent;}
    }
    static NetClient.HeaderDetails parse(Address address,String json){
        NetClient.HeaderDetails absent=new NetClient.HeaderDetails(0,0);
        if(address==null)return absent;
        try{
            JSONObject root=new JSONObject(json),metadata=root.optJSONObject("metadata");
            if(metadata==null||!address.item.equals(metadata.optString("identifier")))return absent;
            JSONArray files=root.optJSONArray("files");
            if(files==null)return absent;
            JSONObject exact=null;
            for(int i=0;i<files.length();i++){
                JSONObject file=files.optJSONObject(i);
                if(file!=null&&address.name.equals(file.optString("name"))){
                    if(exact!=null)return absent;
                    exact=file;
                }
            }
            if(exact==null)return absent;
            return decodeFile(exact,address.compressed);
        }catch(Exception invalid){return absent;}
    }
}
