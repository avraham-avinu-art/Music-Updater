package com.musicupdater.app;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.json.JSONArray;

/** A user-initiated download. Android handles the confirmation and installation. */
final class AppUpdate {
    private static final AtomicBoolean active=new AtomicBoolean();
    private final Activity host;
    private final BiConsumer<String,Boolean> notify;
    private File pending;
    private AppRelease accepted;
    AppUpdate(Activity host,BiConsumer<String,Boolean> notify){this.host=host;this.notify=notify;}
    private boolean cancelled(){return host.isFinishing()||host.isDestroyed()||Thread.currentThread().isInterrupted();}
    void check(){start(null);}
    private void start(AppRelease release){
        if(!active.compareAndSet(false,true)){notify.accept(AppText.apk_busy,false);return;}
        notify.accept(release==null?AppText.apk_checking:AppText.apk_downloading,false);
        new Thread(()->{
            try{
                AppSettings settings=AppSettings.load(host);
                settings.manualNetwork=true;
                String blocked=UpdateConditions.blockedReason(host,settings,false);
                if(!blocked.isEmpty()){notify.accept(blocked,true);return;}
                Store store=Store.get(host);
                NetClient.setBudget(new NetClient.Budget(){
                    private Store.Reservation reservation;
                    public int reserve(int count){
                        reservation=store.reserve(count,settings,NetworkUsage.SCAN,"");
                        return reservation.amount;
                    }
                    public void refund(int unused){store.refund(reservation,unused);}
                });
                if(release==null){
                    String json=NetClient.getText(AppRelease.FEED,Collections.emptyMap(),1024*1024,this::cancelled);
                    AppRelease found=AppRelease.latest(new JSONArray(json));
                    host.runOnUiThread(()->offer(found));
                }else{
                    if(store.remainingGeneralBytes(settings)<release.size){notify.accept(AppText.apk_quota,true);return;}
                    File file=fetch(release);
                    host.runOnUiThread(()->install(file,release));
                }
            }catch(TransferReader.QuotaExceededException limit){notify.accept(AppText.apk_quota,true);}
            catch(Exception failure){notify.accept(AppText.apk_failed,true);}
            finally{NetClient.setBudget(null);active.set(false);}
        },"app-release-download").start();
    }
    private void offer(AppRelease release){
        if(cancelled())return;
        if(release.patch+1<=BuildConfig.VERSION_CODE){notify.accept(AppText.apk_current,false);return;}
        NativeDialogs.builder(host).setTitle(AppText.apk_title)
                .setMessage(AppText.format(AppText.apk_offer,release.version.replace("-native-preview",""),Long.toString((release.size+1048575)/1048576)))
                .setNegativeButton(AppText.cancel_action,null)
                .setPositiveButton(AppText.apk_download,(d,w)->start(release)).show();
    }
    private File fetch(AppRelease release)throws Exception{
        File dir=new File(host.getCacheDir(),"updates");
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Update cache");
        File temp=File.createTempFile("release-",".apk",dir);
        try{
            HttpURLConnection c=NetClient.open(release.url,Collections.emptyMap(),this::cancelled);
            try{
                if(c.getResponseCode()!=200||(c.getContentLengthLong()>=0&&c.getContentLengthLong()!=release.size))
                    throw new IOException("Unexpected APK response");
                try(TransferReader input=new TransferReader(NetClient.responseBody(c),NetClient.currentBudget(),release.size,AppText.apk_quota);
                    FileOutputStream output=new FileOutputStream(temp)){
                    byte[] buffer=new byte[65536];
                    for(long left=release.size;left>0;){
                        if(cancelled())throw new java.io.InterruptedIOException();
                        int n=input.read(buffer,0,(int)Math.min(left,buffer.length));
                        if(n<=0)throw new java.io.EOFException();
                        output.write(buffer,0,n);left-=n;
                    }
                }
            }finally{c.disconnect();NetClient.releaseTracked(c);}
            verify(temp,release);
            File apk=new File(dir,"music-updater.apk");
            java.nio.file.Files.move(temp.toPath(),apk.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return apk;
        }finally{if(temp.exists()&&!temp.delete())android.util.Log.w("MusicUpdater","Update cache cleanup deferred");}
    }
    @SuppressWarnings("deprecation")
    private void verify(File file,AppRelease release)throws Exception{
        PackageManager pm=host.getPackageManager();
        int flags=android.os.Build.VERSION.SDK_INT>=28?PackageManager.GET_SIGNING_CERTIFICATES:PackageManager.GET_SIGNATURES;
        PackageInfo apk=pm.getPackageArchiveInfo(file.getAbsolutePath(),flags);
        PackageInfo installed=pm.getPackageInfo(host.getPackageName(),flags);
        if(apk==null||!host.getPackageName().equals(apk.packageName)||!release.version.equals(apk.versionName)
                ||apk.versionCode<=installed.versionCode||apk.versionCode!=release.patch+1||file.length()!=release.size)
            throw new SecurityException("Invalid release");
        Signature[] current=android.os.Build.VERSION.SDK_INT>=28?installed.signingInfo.getApkContentsSigners():installed.signatures;
        Signature[] candidate=android.os.Build.VERSION.SDK_INT>=28?apk.signingInfo.getApkContentsSigners():apk.signatures;
        if(candidate.length!=1||current.length!=1||!candidate[0].equals(current[0])
                ||!CatalogDeliveryPackage.CERTIFICATE_SHA256.equals(CatalogDeliveryPackage.hex(
                    MessageDigest.getInstance("SHA-256").digest(candidate[0].toByteArray()))))
            throw new SecurityException("Different publisher");
    }
    private void install(File file,AppRelease release){
        if(cancelled())return;
        if(!host.getPackageManager().canRequestPackageInstalls()){
            NativeDialogs.builder(host).setTitle(AppText.apk_title).setMessage(AppText.apk_permission)
                    .setNegativeButton(AppText.cancel_action,null).setPositiveButton(AppText.apk_allow,(d,w)->{
                        try{
                            pending=file;accepted=release;
                            host.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+host.getPackageName())));
                        }catch(RuntimeException failure){pending=null;notify.accept(AppText.apk_failed,true);}
                    }).show();
            return;
        }
        try{
            Uri uri=FileProvider.getUriForFile(host,host.getPackageName()+".updates",file);
            host.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        }catch(RuntimeException failure){notify.accept(AppText.apk_failed,true);}
    }
    void resume(){
        if(pending==null)return;
        File file=pending;AppRelease release=accepted;pending=null;accepted=null;
        if(!host.getPackageManager().canRequestPackageInstalls()){notify.accept(AppText.apk_permission_missing,true);return;}
        new Thread(()->{
            try{verify(file,release);host.runOnUiThread(()->install(file,release));}
            catch(Exception failure){notify.accept(AppText.apk_failed,true);}
        },"verify-app-release").start();
    }
}
