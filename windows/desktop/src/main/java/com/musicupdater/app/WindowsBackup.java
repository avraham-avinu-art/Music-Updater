package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.prefs.Preferences;
import java.util.zip.*;
import static com.musicupdater.app.WindowsCatalog.Track;

/** Portable settings and ordered lists only. Never restore paths, startup or network URLs from a file. */
final class WindowsBackup {
    private static final String MAGIC="MusicUpdater.Windows.1";
    private static final Set<String> FLAGS=Set.of("archives","unpack","removeZip","compareBytes","dailyCatalog","exactGroups","preferSmaller","hebrewDates","filter","news","bot","nigun","shmil");
    private static final Set<String> NUMBERS=Set.of("updateFrom","dailyMb","monthlyMb","maximumMb","deferMb","days","density","resetDay","startSlot","endSlot","weekdays","interval");
    private static final Set<String> STRINGS=Set.of("excluded","preferred","months");
    private static void check(boolean ok)throws IOException{if(!ok)throw new IOException("Invalid backup");}
    private static void validate(String key,String value)throws IOException{
        check(value.length()<=Preferences.MAX_VALUE_LENGTH);
        if(FLAGS.contains(key)){check(value.equals("true")||value.equals("false"));return;}
        if(NUMBERS.contains(key)){
            int n=Integer.parseInt(value);
            check(n>=0&&switch(key){
                case "resetDay"->n>=1&&n<=31;
                case "days"->n<=365;
                case "updateFrom"->n<=java.time.LocalDate.of(9999,12,31).toEpochDay()+1;
                case "density"->n<=2;
                case "startSlot","endSlot"->n<96;
                case "weekdays"->n>=1&&n<=127;
                case "interval"->WindowsSchedule.PERIODS.contains(n);
                default->true;
            });
            return;
        }
        switch(key){
            case "months"->WindowsMonths.valueOf(value);
            case "preferred"->check(WindowsView.preferenceKeys.contains(value));
            case "excluded"->new WindowsLimits(0,0,1,0,0,Arrays.asList(value.split(",")));
            default->throw new IOException("Unknown preference");
        }
    }
    static void export(Path file,boolean lists,Preferences prefs,WindowsLibrary library)throws Exception{
        Path temp=Files.createTempFile(file.getParent(),".backup-",".part");
        try{
            try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(temp))))){
                out.writeUTF(MAGIC);out.writeBoolean(lists);
                if(lists){
                    var names=library.names();Collections.reverse(names);
                    check(names.size()<=10000);out.writeInt(names.size());
                    int remaining=500000;
                    for(String name:names){
                        out.writeUTF(name);var results=library.open(name);remaining-=results.size();
                        check(remaining>=0&&!results.isEmpty());out.writeInt(results.size());
                        for(Track t:results){out.writeUTF(t.source());out.writeUTF(t.id());}
                    }
                }else{
                    Map<String,String> values=new TreeMap<>();
                    for(String key:FLAGS)values.put(key,""+prefs.getBoolean(key,Set.of("compareBytes","filter","nigun","news","bot","shmil").contains(key)));
                    for(String key:NUMBERS)values.put(key,""+prefs.getInt(key,switch(key){
                        case "weekdays"->127;
                        case "interval"->60;
                        case "resetDay","density","days"->1;
                        default->0;
                    }));
                    values.put("months",prefs.get("months","NONE"));
                    values.put("preferred",prefs.get("preferred","no_preference"));
                    values.put("excluded",prefs.get("excluded",""));
                    for(var setting:values.entrySet())validate(setting.getKey(),setting.getValue());
                    out.writeInt(values.size());
                    for(var entry:values.entrySet()){out.writeUTF(entry.getKey());out.writeUTF(entry.getValue());}
                }
            }
            Files.move(temp,file);
        }finally{Files.deleteIfExists(temp);}
    }
    static void restore(Path file,boolean lists,Preferences prefs,WindowsLibrary library,Path catalog)throws Exception{
        check(Files.isRegularFile(file)&&Files.size(file)<=64L*1024*1024);
        try(DataInputStream in=new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file))))){
            check(in.readUTF().equals(MAGIC)&&in.readBoolean()==lists);
            int count=in.readInt();check(count>=0&&count<=(lists?10000:48));
            if(lists){
                var rows=new ArrayList<Map.Entry<String,List<Track>>>();
                Map<String,Track> loaded=new HashMap<>();
                try(var db=WindowsCatalog.open(catalog);var query=db.prepareStatement(
                        "SELECT i.start,i.item,coalesce(f.size,0),d.smart_group,coalesce(f.duration_ms,0) FROM items i JOIN catalog_duplicate_index d USING(source,id) LEFT JOIN catalog_file_info f USING(source,id) WHERE i.source=? AND i.id=?")){
                    int remaining=500000;
                    for(int i=0;i<count;i++){
                        String name=in.readUTF();int n=in.readInt();check(!name.isBlank()&&name.length()<=4096&&n>0&&n<=remaining);remaining-=n;
                        List<Track> tracks=new ArrayList<>();
                        for(int j=0;j<n;j++){
                            String source=in.readUTF(),id=in.readUTF();
                            check(Set.of("nigun","bot","news","shmil").contains(source)&&id.length()<2048);
                            String key=source+"\n"+id;
                            Track t=loaded.get(key);
                            if(t==null){
                                query.setString(1,source);query.setString(2,id);
                                try(ResultSet r=query.executeQuery()){
                                    check(r.next());
                                    var song=new org.json.JSONObject(r.getString(2));
                                    check((WindowsZip.MIME.equals(song.optString("mime"))||WindowsDownloads.supported(song.optString("mime","audio/mpeg")))&&WindowsCatalog.allowed(source,id));
                                    t=new Track(source,id,song.optString("artist"),song.optString("title"),song.optString("url"),r.getLong(1),
                                            r.getLong(3),r.getLong(4),song.optString("mime","audio/mpeg"),song.optString("botIdentity"),song.optString("botRevision"),r.getLong(5));
                                    loaded.put(key,t);
                                }
                            }
                            tracks.add(t);
                        }
                        rows.add(Map.entry(name,tracks));
                    }
                }
                check(in.read()==-1);library.importLists(rows);
            }else{
                Map<String,String> values=new HashMap<>();
                for(int i=0;i<count;i++){
                    String key=in.readUTF(),value=in.readUTF();validate(key,value);
                    check(values.put(key,value)==null);
                }
                values.putIfAbsent("updateFrom","0");
                if(!values.containsKey("archives")&&!values.containsKey("unpack")&&!values.containsKey("removeZip")){
                    for(String key:List.of("archives","unpack","removeZip"))values.put(key,"false");
                }
                check(in.read()==-1&&values.size()==FLAGS.size()+NUMBERS.size()+STRINGS.size());
                Map<String,String> previous=new HashMap<>();
                values.keySet().forEach(k->previous.put(k,prefs.get(k,null)));
                try{values.forEach(prefs::put);prefs.flush();}
                catch(Exception failed){
                    previous.forEach((k,v)->{if(v==null)prefs.remove(k);else prefs.put(k,v);});prefs.flush();throw failed;
                }
            }
        }
    }
}
