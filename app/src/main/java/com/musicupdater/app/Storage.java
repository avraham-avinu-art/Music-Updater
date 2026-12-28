package com.musicupdater.app;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** SAF, app Music directories and explicitly registered shared-storage destinations. */
public final class Storage {
    private final Context ctx; private final Store store; private final AppSettings settings;
    private final boolean searchDownload;
    final AlbumGrouping.Plan albums=new AlbumGrouping.Plan();
    public static final String SEARCH_FOLDER = AppText.storage_search_folder;
    public Storage(Context ctx, Store store, AppSettings settings) { this(ctx, store, settings, false); }
    public Storage(Context ctx, Store store, AppSettings settings, boolean searchDownload) {
        this.ctx = ctx; this.store = store; this.settings = settings; this.searchDownload = searchDownload;
    }
    public DocumentFile root() throws IOException {
        if (settings.treeUri.isEmpty()) throw new UserMessage.Io(AppText.storage_root);
        DocumentFile root;
        try { root = document(Uri.parse(settings.treeUri), true); }
        catch (Exception e) { throw new UserMessage.Io(AppText.storage_root_2, e); }
        if (root == null || !root.exists() || !root.isDirectory() || !root.canRead() || !root.canWrite())
            throw new UserMessage.Io(AppText.storage_ioexception);
        return root;
    }
    public boolean exists(String uri) {
        try { DocumentFile f = document(Uri.parse(uri), false); return f != null && f.isFile() && f.exists() && f.canRead(); }
        catch (Exception e) { return false; }
    }
    private DocumentFile document(Uri uri, boolean rootOnly) throws IOException {
        if ("file".equals(uri.getScheme())) return DocumentFile.fromFile(localFile(uri, rootOnly));
        if (!"content".equals(uri.getScheme())) throw new UserMessage.Io(AppText.shared_music_provider_file_not_found_exception);
        if (rootOnly && !android.provider.DocumentsContract.isTreeUri(uri)) throw new UserMessage.Io(AppText.managed_music_directory_ioexception_4);
        return rootOnly ? DocumentFile.fromTreeUri(ctx, uri) : DocumentFile.fromSingleUri(ctx, uri);
    }
    private File localFile(Uri uri, boolean rootOnly) throws IOException {
        try { return ManagedMusicDirectory.requireFile(ctx, uri, rootOnly); }
        catch (IOException notManaged) { return SharedMusicDirectory.requireFile(ctx, uri, rootOnly); }
    }
    /** No file:// URI is ever sent to an external player. */
    public Uri playbackUri(String value) throws IOException {
        Uri uri = Uri.parse(value);
        if (!exists(value)) throw new UserMessage.Io(AppText.storage_playback_uri);
        if ("file".equals(uri.getScheme())) {
            File managed = null;
            try { managed = ManagedMusicDirectory.requireFile(ctx, uri, false); }
            catch (IOException notManaged) { /* Shared files use a token, never a broad FileProvider root. */ }
            if (managed != null) {
                try { return FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".files", managed); }
                catch (IllegalArgumentException error) { throw new UserMessage.Io(AppText.storage_playback_uri_2, error); }
            }
            return SharedMusicProvider.uriForFile(ctx, SharedMusicDirectory.requireFile(ctx, uri, false));
        }
        if (!"content".equals(uri.getScheme())) throw new UserMessage.Io(AppText.shared_music_provider_file_not_found_exception);
        return uri;
    }
    public static final class IndexResult { public int checked, hashed, failed, accepted; public boolean incomplete; }
    public IndexResult index(BooleanSupplier cancelled, Consumer<String> progress) throws Exception {
        return index(cancelled, progress, false);
    }
    public IndexResult index(BooleanSupplier cancelled, Consumer<String> progress, boolean revealLibrary) throws Exception {
        DocumentFile root = root(); IndexResult result = new IndexResult();
        Set<String> unseen = store.indexedUris(settings.treeUri);
        ArrayDeque<DocumentFile> todo = new ArrayDeque<>(); Set<String> visited = new HashSet<>(); todo.add(root);
        while (!todo.isEmpty()) {
            if (cancelled.getAsBoolean()) throw new InterruptedException(AppText.storage_index);
            DocumentFile dir = todo.removeFirst();
            if ("file".equals(dir.getUri().getScheme())) dir = document(dir.getUri(), false);
            if (!visited.add(dir.getUri().toString())) continue;
            if (visited.size() > 20000 || result.checked > 50000) { result.incomplete = true; break; }
            java.util.Map<Uri,ReferenceInfo> info=new java.util.HashMap<>();
            java.util.List<DocumentFile> files;
            try{files=directoryChildren(dir,info,cancelled);}
            catch(IOException|RuntimeException unavailable){result.failed++;continue;}
            for (DocumentFile file : files) {
                if (cancelled.getAsBoolean()) throw new InterruptedException(AppText.storage_index);
                if ("file".equals(file.getUri().getScheme())) {
                    try { file = document(file.getUri(), false); }
                    catch (IOException outsideRoot) { result.failed++; continue; }
                }
                ReferenceInfo entry=info.get(file.getUri());
                String name=entry!=null&&entry.name!=null?entry.name:file.getName();
                String type=entry!=null&&entry.type!=null?entry.type:file.getType();
                if(android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(type)
                        ||(entry==null||type==null||type.isEmpty())&&file.isDirectory()){
                    if("MusicUpdater-Player".equals(name)){
                        try{if(playerSession(file,cancelled))continue;}
                        catch(IOException|RuntimeException unavailable){result.failed++;continue;}
                    }
                    todo.add(file);
                    continue;
                }
                if(name==null||name.startsWith(".mu-")||!isAudio(name,type))continue;
                result.checked++;
                if(!readable(file,entry)){result.failed++;continue;}
                String uri=file.getUri().toString();
                unseen.remove(uri);
                long size=entry==null?file.length():entry.size;
                long modified=entry==null?file.lastModified():entry.modified;
                Store.LibraryIndex state=store.libraryIndex(uri,size,modified);
                boolean unchanged=state!=Store.LibraryIndex.CHANGED;
                if(state==Store.LibraryIndex.CURRENT||state==Store.LibraryIndex.HIDDEN){
                    if(revealLibrary&&state==Store.LibraryIndex.HIDDEN)store.revealLibraryFile(uri);
                    result.accepted++;continue;
                }
                try {
                    if (!unchanged) {
                        AudioHasher.Hashes hashes = hashDocument(file.getUri(),name,type,cancelled);
                        store.recordFile(uri,settings.treeUri,name,hashes.size,modified,hashes);
                        store.recordExisting(uri, name, hashes); result.hashed++;
                    }
                    // A replaced tagless file must not inherit a previous recording's artist/title.
                    AudioMetadata.Value metadata = CompressedFile.is(name,type)?AudioMetadata.empty():
                            (entry==null?metadata(uri,cancelled):AudioMetadata.read(ctx,file.getUri(),cancelled))
                                    .fallback(unchanged?store.savedMetadata(uri):null);
                    store.recordMetadata(uri, metadata); store.updateExistingMetadata(uri, metadata);
                    if (revealLibrary) store.revealLibraryFile(uri);
                    result.accepted++;
                    // Acoustic decoding is lazy: only suspected title matches are analyzed.
                    if (result.checked % 5 == 0) progress.accept(AppText.format(AppText.storage_index_progress, result.checked));
                } catch (InterruptedException e) { throw e; }
                catch (Exception e) { result.failed++; }
            }
        }
        if (!result.incomplete && result.failed == 0) {
            for (String uri : unseen) {
                if (cancelled.getAsBoolean()) throw new InterruptedException(AppText.storage_index);
                if (confirmedMissing(Uri.parse(uri))) store.forgetUnavailableFile(uri);
            }
        }
        return result;
    }

    /** External scan is explicitly invoked, read-only, and never inserts library/song rows. */
    /** DocumentFile.listFiles can silently return an empty array when a provider fails.
     * Only an observed, complete directory listing may remove previous index entries. */
    private static final class ReferenceInfo {
        final String name,type;
        final long size,modified;
        ReferenceInfo(android.database.Cursor cursor){
            name=cursor.getString(cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME));
            type=cursor.getString(cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE));
            size=cursor.getLong(cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_SIZE));
            modified=cursor.getLong(cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED));
        }
    }
    private boolean playerSession(DocumentFile dir,BooleanSupplier cancelled)throws IOException,InterruptedException{
        java.util.Map<Uri,ReferenceInfo> info=new java.util.HashMap<>();
        for(DocumentFile child:directoryChildren(dir,info,cancelled)){
            ReferenceInfo row=info.get(child.getUri());
            String name=row!=null&&row.name!=null?row.name:child.getName();
            if("player-session.txt".equals(name)||"Played".equals(name))return true;
        }
        return false;
    }
    private boolean readable(DocumentFile file,ReferenceInfo info){
        if(info==null||info.type==null||info.type.isEmpty())return file.canRead();
        return ctx.checkCallingOrSelfUriPermission(file.getUri(),android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                ==android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
    private java.util.List<DocumentFile> directoryChildren(DocumentFile directory,java.util.Map<Uri,ReferenceInfo> info,
            BooleanSupplier cancelled)throws IOException,InterruptedException{
        try{return queryChildren(directory,info,cancelled);}
        catch(IllegalArgumentException|UnsupportedOperationException unsupported){
            info.clear();
            return queryChildren(directory,null,cancelled);
        }
    }
    private java.util.List<DocumentFile> queryChildren(DocumentFile directory,java.util.Map<Uri,ReferenceInfo> info,
            BooleanSupplier cancelled)throws IOException,InterruptedException{
        Uri uri = directory.getUri();
        java.util.List<DocumentFile> children = new java.util.ArrayList<>();
        if ("file".equals(uri.getScheme())) {
            File[] files = localFile(uri, false).listFiles();
            if (files == null) throw new UserMessage.Io(AppText.reference_folder_unreadable);
            for(File file:files){
                if((children.size()&63)==0&&cancelled.getAsBoolean())throw new InterruptedException(AppText.storage_index);
                children.add(DocumentFile.fromFile(file));
            }
            return children;
        }
        Uri listing = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(uri,
                android.provider.DocumentsContract.getDocumentId(uri));
        String id = android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID;
        try (android.database.Cursor rows = ctx.getContentResolver().query(listing, info==null?new String[]{id}:new String[]{
                id,android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                android.provider.DocumentsContract.Document.COLUMN_SIZE,
                android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
            if (rows == null || rows.getExtras().getBoolean(android.provider.DocumentsContract.EXTRA_LOADING)
                    || rows.getExtras().getString(android.provider.DocumentsContract.EXTRA_ERROR) != null)
                throw new UserMessage.Io(AppText.reference_folder_unreadable);
            while (rows.moveToNext()) {
                if((children.size()&63)==0&&cancelled.getAsBoolean())throw new InterruptedException(AppText.storage_index);
                Uri child = android.provider.DocumentsContract.buildDocumentUriUsingTree(uri, rows.getString(rows.getColumnIndexOrThrow(id)));
                if(info!=null)info.put(child,new ReferenceInfo(rows));
                children.add(DocumentFile.fromSingleUri(ctx, child));
            }
        }
        return children;
    }

    public IndexResult indexReference(String tree,BooleanSupplier cancelled,Consumer<String> progress) throws Exception {
        if (tree.isEmpty()) throw new UserMessage.Io(AppText.reference_choose_first);
        DocumentFile root=document(Uri.parse(tree),true);
        if(root==null || !root.exists() || !root.isDirectory() || !root.canRead()) throw new UserMessage.Io(AppText.reference_folder_unreadable);
        IndexResult result=new IndexResult();
        ArrayDeque<DocumentFile> todo=new ArrayDeque<>();Set<String> visited=new HashSet<>();todo.add(root);
        store.beginReferenceScan();
        Store.ReferenceBatch batch=store.new ReferenceBatch(tree);
        boolean committed=false;
        try {
            while(!todo.isEmpty()) {
                if(cancelled.getAsBoolean())throw new InterruptedException(AppText.storage_index);
                DocumentFile dir=todo.removeFirst();
                if("file".equals(dir.getUri().getScheme()))dir=document(dir.getUri(),false);
                if(!visited.add(dir.getUri().toString()))continue;
                if(visited.size()>20000||result.checked>=50000){result.incomplete=true;break;}
                if(!dir.canRead()){result.failed++;continue;}
                java.util.List<DocumentFile> children;
                java.util.Map<Uri,ReferenceInfo> info=new java.util.HashMap<>();
                try { children = directoryChildren(dir,info,cancelled); }
                catch (IOException | RuntimeException unavailable) { result.failed++; continue; }
                for(DocumentFile item:children) {
                    if(cancelled.getAsBoolean())throw new InterruptedException(AppText.storage_index);
                    if(result.checked>=50000){result.incomplete=true;break;}
                    DocumentFile file=item;
                    if("file".equals(file.getUri().getScheme()))try{file=document(file.getUri(),false);}catch(IOException denied){result.failed++;continue;}
                    ReferenceInfo entry=info.get(file.getUri());
                    String type=entry!=null&&entry.type!=null?entry.type:file.getType();
                    if(android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(type)
                            ||(type==null&&file.isDirectory())){todo.add(file);continue;}
                    String name=entry!=null&&entry.name!=null?entry.name:file.getName();
                    if(name==null||name.startsWith(".mu-")||!isAudio(name,type))continue;
                    result.checked++;
                    try{
                        if(!readable(file,entry)){result.failed++;continue;}
                        String uri=file.getUri().toString();
                        long size=entry==null?file.length():entry.size,modified=entry==null?file.lastModified():entry.modified;
                        if(!settings.duplicateAudio)batch.quick(uri,name,size,modified);
                        else if(!batch.reuseAudio(uri,name,size,modified)){
                            AudioHasher.Hashes hash=hashDocument(file.getUri(),name,type,cancelled);
                            AudioMetadata.Value tags=CompressedFile.is(name,type)?AudioMetadata.empty():
                                    ("content".equals(file.getUri().getScheme())?AudioMetadata.read(ctx,file.getUri(),cancelled):metadata(uri,cancelled));
                            batch.audio(uri,name,modified,hash,tags);
                            result.hashed++;
                        }
                        result.accepted++;
                        if(result.checked%10==0)progress.accept(AppText.format(AppText.storage_index_progress,result.checked));
                    }catch(InterruptedException stopped){throw stopped;}catch(Exception unavailable){result.failed++;}
                    batch.flushIfFull();
                }
            }
            if(cancelled.getAsBoolean())throw new InterruptedException(AppText.storage_index);
            batch.flush();
            store.finishReferenceScan(tree,!result.incomplete&&result.failed==0);
            committed=true;return result;
        }catch(InterruptedException stopped){
            // Merge only fully staged files. A partial traversal cannot prove deletions.
            if(result.accepted>0){
                batch.flush();
                store.finishReferenceScan(tree,false,result.accepted);
                committed=true;
            }
            throw stopped;
        }finally{if(!committed)store.discardReferenceStage();}
    }

    private boolean confirmedMissing(Uri uri) {
        try {
            if ("file".equals(uri.getScheme())) return java.nio.file.Files.notExists(localFile(uri, false).toPath());
            // A null cursor or denied permission can mean an offline provider. Only
            // a successful lookup with no matching document establishes absence.
            try (android.database.Cursor result = ctx.getContentResolver().query(uri,
                    new String[]{android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
                return result != null && !result.moveToFirst();
            }
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    public boolean unchanged(Store.AudioFile indexed) {
        if (indexed == null) return false;
        try {
            DocumentFile current = document(Uri.parse(indexed.uri), false);
            return current != null && current.isFile() && current.canRead() && current.length() == indexed.size
                    && (indexed.modified <= 0 || current.lastModified() == indexed.modified);
        } catch (Exception unavailable) { return false; }
    }
    public AudioMetadata.Value metadata(String value, BooleanSupplier cancelled) throws Exception {
        Uri uri = Uri.parse(value); DocumentFile checked = document(uri, false);
        if (checked == null || !checked.isFile()) throw new UserMessage.Io(AppText.storage_metadata);
        return "file".equals(uri.getScheme()) ? AudioMetadata.read(localFile(uri, false), cancelled) : AudioMetadata.read(ctx, uri, cancelled);
    }
    public AcousticFingerprint.Result fingerprint(String value, BooleanSupplier cancelled) throws Exception {
        Uri uri = Uri.parse(value); DocumentFile checked = document(uri, false);
        if (checked == null || !checked.isFile()) throw new UserMessage.Io(AppText.storage_metadata);
        return "file".equals(uri.getScheme()) ? AcousticFingerprint.read(localFile(uri, false), cancelled) : AcousticFingerprint.read(ctx, uri, cancelled);
    }
    boolean removeVerifiedCopy(String id,String target,String keep,BooleanSupplier cancelled) throws Exception {
        if(target.isEmpty()||keep.isEmpty()||target.equals(keep)||!target.equals(store.uriForSong(id))
                ||!keep.equals(store.otherLibraryCopy(target)))return false;
        Uri a=Uri.parse(target),b=Uri.parse(keep);
        if(!java.util.Objects.equals(a.getScheme(),b.getScheme()))return false;
        if("file".equals(a.getScheme())){
            if(localFile(a,false).getCanonicalFile().equals(localFile(b,false).getCanonicalFile()))return false;
        }else if("content".equals(a.getScheme())){
            if(!java.util.Objects.equals(a.getAuthority(),b.getAuthority())
                    ||!android.provider.DocumentsContract.isDocumentUri(ctx,a)
                    ||!android.provider.DocumentsContract.isDocumentUri(ctx,b)
                    ||android.provider.DocumentsContract.getDocumentId(a).equals(android.provider.DocumentsContract.getDocumentId(b)))return false;
        }else return false;
        DocumentFile selected=document(a,false);
        Store.AudioFile first=store.audioFile(target),second=store.audioFile(keep);
        if(selected==null||!selected.isFile()||!selected.canWrite()||!unchanged(first)||!unchanged(second))return false;
        AudioHasher.Hashes retained=hashDocument(b,cancelled),removed=hashDocument(a,cancelled);
        if(cancelled.getAsBoolean()||removed.size<=0||removed.size!=retained.size||removed.fullSha256.isEmpty()
                ||!removed.fullSha256.equals(retained.fullSha256)||!store.matchesIndexedContent(target,removed.fullSha256)
                ||!unchanged(first)||!unchanged(second)
                ||!target.equals(store.uriForSong(id))||!keep.equals(store.otherLibraryCopy(target)))return false;
        if(!selected.delete())return false;
        store.forgetUnavailableFile(target);
        return true;
    }

    boolean verifiedTrack(String uri, AudioHasher.Hashes expected, BooleanSupplier cancelled) throws Exception {
        if(uri.isEmpty() || expected.fullSha256.isEmpty() || !unchanged(store.audioFile(uri)))return false;
        AudioHasher.Hashes actual=hashDocument(Uri.parse(uri),cancelled);
        return expected.size==actual.size && expected.fullSha256.equals(actual.fullSha256);
    }

    private AudioHasher.Hashes hashDocument(Uri uri, BooleanSupplier cancelled) throws Exception {
        DocumentFile item=document(uri,false);
        return hashDocument(uri,item.getName(),item.getType(),cancelled);
    }

    private AudioHasher.Hashes hashDocument(Uri uri,String name,String mime,BooleanSupplier cancelled) throws Exception {
        if(CompressedFile.is(name,mime)){
            try(InputStream in="file".equals(uri.getScheme())?new FileInputStream(localFile(uri,false)):ctx.getContentResolver().openInputStream(uri)){
                if(in==null)throw new IOException("Unavailable compressed file");
                return CompressedFile.hash(in,name,mime,cancelled);
            }
        }
        if ("file".equals(uri.getScheme())) return AudioHasher.hash(localFile(uri, false), cancelled);
        if (!"content".equals(uri.getScheme())) throw new UserMessage.Io(AppText.shared_music_provider_file_not_found_exception);
        try {
            ParcelFileDescriptor fd = ctx.getContentResolver().openFileDescriptor(uri, "r");
            if (fd == null) throw new UserMessage.Io(AppText.storage_hash_document);
            try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(fd)) { return AudioHasher.hash(input.getChannel(), cancelled); }
        } catch (InterruptedException e) { throw e; }
        catch (Exception noSeek) {
            try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new UserMessage.Io(AppText.storage_hash_document_2, noSeek);
                return AudioHasher.hashStream(in, cancelled);
            }
        }
    }
    static String storageStem(Song song){
        String originalTitle=song.sourceTitle.isEmpty()?song.title:song.sourceTitle;
        String stem = CoreRules.safeName(originalTitle.replaceAll("(?i)\\.(mp3|m4a|aac|flac|ogg|opus|wav)$", ""));
        if(CompressedFile.is(song))stem=CoreRules.safeName(CompressedFile.strip(originalTitle));
        return stem;
    }
    private static final java.util.regex.Pattern AUDIO_NAME=java.util.regex.Pattern.compile(".*\\.(mp3|m4a|aac|flac|ogg|opus|wav)$");
    private static boolean isAudio(String name, String mime) {
        return CompressedFile.is(name,mime) || (mime != null && mime.startsWith("audio/")) || AUDIO_NAME.matcher(name.toLowerCase(Locale.ROOT)).matches();
    }
    public String monthFolder(long date) {
        return monthFolder(settings.folderMode, date, ZoneId.systemDefault());
    }
    /** UI examples and new files share this formatter; existing folders are never renamed or moved. */
    static String monthFolder(String mode, long date, ZoneId zone) {
        if ("none".equals(mode)) return "";
        if (date <= 0) return AppText.home_date_label;
        if ("hebrew".equals(mode)) {
            // java.util normalizes fixed offsets to an ICU-supported ID, e.g. GMT+03:00.
            android.icu.util.TimeZone calendarZone = android.icu.util.TimeZone.getTimeZone(java.util.TimeZone.getTimeZone(zone).getID());
            android.icu.util.HebrewCalendar cal = new android.icu.util.HebrewCalendar(calendarZone, Locale.ROOT);
            cal.setTimeInMillis(date);
            int year = cal.get(android.icu.util.Calendar.YEAR), month = cal.get(android.icu.util.Calendar.MONTH);
            String[] names = {AppText.calendar_month_tishrei,AppText.calendar_month_cheshvan,AppText.calendar_month_kislev,AppText.calendar_month_tevet,AppText.calendar_month_shevat,AppText.calendar_month_adar_first,AppText.calendar_month_adar,AppText.calendar_month_nisan,AppText.calendar_month_iyar,AppText.calendar_month_sivan,AppText.calendar_month_tammuz,AppText.calendar_month_av,AppText.calendar_month_elul};
            if (month == 6 && isHebrewLeapYear(year)) names[6] = AppText.calendar_month_adar_second;
            return names[month] + " " + HebrewYearFormatter.format(year);
        }
        return CoreRules.gregorianMonth(date, zone);
    }
    static JSONObject folderExamples(long date, ZoneId zone) {
        JSONObject examples = new JSONObject();
        try {
            for (String mode : new String[]{"none", "gregorian", "hebrew"}) examples.put(mode, monthFolder(mode, date, zone));
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        return examples;
    }
    static boolean isHebrewLeapYear(int year) { return ((7 * year + 1) % 19) < 7; }
    /** A file-backed target permits direct hidden staging in the selected root.
     * SAF content providers still need their separately validated publish path. */
    File downloadStagingDirectory() throws IOException {
        DocumentFile selected=root();
        return "file".equals(selected.getUri().getScheme())?localFile(selected.getUri(),true):null;
    }
    public String save(File source, Song song, AudioHasher.Hashes hashes, BooleanSupplier cancelled) throws Exception {
        return save(source, song, hashes, cancelled, null, null);
    }
    public String save(File source, Song song, AudioHasher.Hashes hashes, BooleanSupplier cancelled,
                       AudioMetadata.Value metadata, AcousticFingerprint.Result acoustic) throws Exception {
        return save(source, song, hashes, cancelled, metadata, acoustic, "");
    }
    String save(File source, Song song, AudioHasher.Hashes hashes, BooleanSupplier cancelled,
                AudioMetadata.Value metadata, AcousticFingerprint.Result acoustic, String transfer) throws Exception {
        DocumentFile folder = root(); String month = searchDownload ? "" : monthFolder(settings.folderMode,song.date,
                "publication".equals(song.dateKind)?ZoneId.of("Asia/Jerusalem"):ZoneId.systemDefault());
        boolean direct="file".equals(folder.getUri().getScheme())&&source.getName().startsWith(".mu-")
                &&source.getName().endsWith(".part")&&source.getCanonicalFile().getParentFile().equals(localFile(folder.getUri(),true));
        if (searchDownload) folder = directory(folder, SEARCH_FOLDER, AppText.storage_save);
        AlbumGrouping.Group album = settings.driveAlbums ? albums.identify(song) : new AlbumGrouping.Group("", "");
        String albumScope = settings.treeUri + (searchDownload ? "\u0000search" : "");
        String albumKey = album.present() ? AlbumGrouping.stateKey(albumScope, album) : "", albumName = album.name;
        if (album.present()) {
            try {
                JSONObject previous = new JSONObject(store.readState(albumKey, "{}"));
                String oldMonth = previous.optString("month"), oldName = previous.optString("name");
                if (previous.has("month") && (!searchDownload || oldMonth.isEmpty())
                        && AlbumGrouping.safePart(oldMonth, true) && AlbumGrouping.safePart(oldName, false)) {
                    month = oldMonth; albumName = oldName;
                }
            } catch (org.json.JSONException invalidMapping) { /* Recreate a safe mapping from the current source metadata. */ }
        }
        if (!month.isEmpty()) folder = directory(folder, month, AppText.storage_save_2);
        if (album.present()) folder = directory(folder, albumName, AppText.storage_save_3);
        // A matching single elsewhere must not leave a hole in a protected album.
        // Reuse only a byte-identical copy in this exact destination directory.
        if(settings.filterDuplicates && settings.completeAlbums && album.present()){
            java.util.Set<String> candidates=store.exactCopies(hashes.fullSha256);
            if(!candidates.isEmpty())for(DocumentFile existing:folder.listFiles()){
                if(cancelled.getAsBoolean())throw new InterruptedException();
                String uri=existing.getUri().toString();
                if(!candidates.contains(uri)||!verifiedTrack(uri,hashes,cancelled))continue;
                if(!song.id.startsWith("extracted:"))store.completeSaved(song,uri,transfer);
                return uri;
            }
        }
        String stem = storageStem(song);
        String name = stem + hashes.extension;
        if (folder.findFile(name) != null) name = stem + " [" + hashes.fullSha256.substring(0, 10) + "]" + hashes.extension;
        // A content collision with a different existing file never overwrites it.
        for (int n = 2; folder.findFile(name) != null; n++) name = stem + " [" + hashes.fullSha256.substring(0, 10) + "-" + n + "]" + hashes.extension;
        DocumentFile dest = direct?DocumentFile.fromFile(source):folder.createFile(hashes.mime, ".mu-" + UUID.randomUUID() + ".part");
        if (dest == null) throw new UserMessage.Io(AppText.storage_save_4);
        if ("file".equals(dest.getUri().getScheme())) dest = document(dest.getUri(), false);
        String pendingUri = dest.getUri().toString();
        // Direct staging is already registered before downloading its first byte.
        if(!direct)store.pending(pendingUri, song.id, settings.treeUri, source.length());
        boolean saved = false;
        try {
            if(!direct)try (InputStream in = new FileInputStream(source); OutputStream out = output(dest.getUri())) {
                if (out == null) throw new UserMessage.Io(AppText.storage_save_5);
                StagedCopy.copy(in,out,hashes.size,cancelled);
            }
            if (dest.length() != hashes.size || source.length()!=hashes.size) throw new UserMessage.Io(AppText.storage_save_6);
            if (cancelled.getAsBoolean()) throw new InterruptedException(AppText.download_engine_check);
            if ("file".equals(dest.getUri().getScheme())) {
                File temporary = localFile(dest.getUri(), false);
                File target = localFile(Uri.fromFile(new File(localFile(folder.getUri(),false), name)), false);
                // No REPLACE_EXISTING: a file created after our name check must never be overwritten.
                java.nio.file.Files.move(temporary.toPath(), target.toPath());
                dest = DocumentFile.fromFile(target);
            } else if (!dest.renameTo(name)) {
                // Some Android providers move the file, then fail while looking up metadata
                // using its old document ID. Recover only the exact expected bytes.
                DocumentFile recovered = !dest.exists() ? folder.findFile(name) : null;
                if (recovered == null || !recovered.isFile() || recovered.length() != source.length()
                        || !hashes.fullSha256.equals(hashDocument(recovered.getUri(), cancelled).fullSha256))
                    throw new UserMessage.Io(AppText.storage_ioexception_2);
                dest = recovered;
            }
            String uri = dest.getUri().toString();
            store.recordFile(uri, settings.treeUri, name, hashes.size, dest.lastModified(), hashes);
            if (metadata != null) store.recordMetadata(uri, metadata);
            if (acoustic != null) store.recordFingerprint(uri, acoustic);
            if (album.present()) store.state(albumKey, new JSONObject().put("month", month).put("name", albumName).toString());
            store.completeSaved(song, uri, transfer); saved = true;
            // Completion is the commit point. A later cleanup failure must never delete
            // a successfully committed file or its durable download-history evidence.
            // The completion transaction already removed all pending rows for this song.
            return uri;
        } finally {
            if (!saved) {
                try {
                    DocumentFile checked = document(dest.getUri(), false);
                    if (checked.delete() || !checked.exists()) store.removePending(pendingUri);
                } catch (IOException unavailable) { /* Retain pending state until access is restored. */ }
            }
        }
    }
    private DocumentFile directory(DocumentFile parent, String name, String error) throws IOException {
        if (!AlbumGrouping.safePart(name, false)) throw new IOException(error);
        DocumentFile child = parent.findFile(name);
        if (child == null) child = parent.createDirectory(name);
        if (child != null && "file".equals(child.getUri().getScheme())) child = document(child.getUri(), false);
        if (child == null || !child.isDirectory() || !child.canWrite()) throw new IOException(error);
        return child;
    }
    private OutputStream output(Uri uri) throws IOException {
        if ("file".equals(uri.getScheme())) return new FileOutputStream(localFile(uri, false));
        if (!"content".equals(uri.getScheme())) throw new UserMessage.Io(AppText.shared_music_provider_file_not_found_exception);
        return ctx.getContentResolver().openOutputStream(uri, "wt");
    }
    /** Only incomplete documents created by this app are eligible for cleanup. */
    public void cleanPending() {
        JSONArray rows = store.pendingFiles();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i); if (row == null) continue;
            String uri = row.optString("uri");
            try {
                DocumentFile f = document(Uri.parse(uri), false);
                if (f == null || !f.exists()) { store.removePending(uri); continue; }
                String name = f.getName();
                if (name != null && name.startsWith(".mu-") && f.delete()) store.removePending(uri);
            } catch (Exception ignored) { /* Permission can be restored by selecting the folder again. */ }
        }
    }
}
