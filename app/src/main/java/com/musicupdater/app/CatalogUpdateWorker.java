package com.musicupdater.app;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.*;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/** Independent of song downloads, including their destination and schedule. */
public final class CatalogUpdateWorker extends Worker {
    private static final String DAILY="daily-signed-catalog", NOW="manual-signed-catalog";
    private static volatile boolean running;
    static boolean running(){return running;}
    public CatalogUpdateWorker(@NonNull Context context,@NonNull WorkerParameters parameters){
        super(context,parameters);
    }
    static void schedule(Context context,AppSettings settings){
        WorkManager manager=WorkManager.getInstance(context);
        if(BuildConfig.PERSONAL_EDITION||!settings.catalogAuto){manager.cancelUniqueWork(DAILY);return;}
        Constraints constraints=new Constraints.Builder()
                .setRequiredNetworkType(settings.wifiOnly?NetworkType.UNMETERED:NetworkType.CONNECTED)
                .setRequiresCharging(settings.chargingOnly).setRequiresStorageNotLow(true).build();
        manager.enqueueUniquePeriodicWork(DAILY,ExistingPeriodicWorkPolicy.UPDATE,
                new PeriodicWorkRequest.Builder(CatalogUpdateWorker.class,24,TimeUnit.HOURS)
                        .setConstraints(constraints).build());
    }
    static void manual(Context context){
        if(BuildConfig.PERSONAL_EDITION)return;
        WorkManager.getInstance(context).enqueueUniqueWork(NOW,ExistingWorkPolicy.KEEP,
                new OneTimeWorkRequest.Builder(CatalogUpdateWorker.class)
                        .setInputData(new Data.Builder().putBoolean("manual",true).build()).build());
    }
    private boolean cancelled(){return isStopped()||Thread.currentThread().isInterrupted();}
    private void download(CatalogDeliveryPackage.Manifest m, File temp) throws Exception {
        HttpURLConnection connection=NetClient.open(m.packageUrl(),Collections.emptyMap(),this::cancelled);
        try{
            long length=connection.getContentLengthLong();
            if(connection.getResponseCode()!=200||(length>=0&&length!=m.gzipBytes))throw new IOException("Unexpected catalog response");
            try(TransferReader input=new TransferReader(NetClient.responseBody(connection),NetClient.currentBudget(),
                    m.gzipBytes,AppText.catalog_quota);
                FileOutputStream output=new FileOutputStream(temp)){
                byte[] buffer=new byte[65536];
                long left=m.gzipBytes;
                while(left>0){
                    if(cancelled())throw new java.io.InterruptedIOException();
                    int n=input.read(buffer,0,(int)Math.min(left,buffer.length));
                    if(n<=0)throw new java.io.EOFException();
                    output.write(buffer,0,n);left-=n;
                }
            }
        }finally{connection.disconnect();NetClient.releaseTracked(connection);}
    }
    @NonNull @Override public Result doWork(){
        Context context=getApplicationContext();
        AppSettings settings=AppSettings.load(context);
        boolean manual=getInputData().getBoolean("manual",false);
        if(BuildConfig.PERSONAL_EDITION||(!manual&&!settings.catalogAuto))return Result.success();
        settings.manualNetwork=manual;
        App.prepareData(context);
        Store store=Store.get(context);
        String blocked=UpdateConditions.blockedReason(context,settings,false);
        if(!blocked.isEmpty()){
            store.state("catalogUpdateResult","network");Store.uiChanged();
            return manual?Result.failure():Result.retry();
        }
        synchronized(CatalogUpdateWorker.class){
            if(running)return Result.success();
            running=true;
        }
        Store.uiChanged();
        File temp=new File(context.getCacheDir(),"signed-catalog.part");
        NetClient.Budget previous=NetClient.currentBudget();
        try{
            NetClient.setBudget(new NetClient.Budget(){
                private Store.Reservation reservation;
                public int reserve(int requested){
                    reservation=store.reserve(requested,settings,NetworkUsage.SCAN,"");
                    return reservation.amount;
                }
                public void refund(int unused){store.refund(reservation,unused);}
            });
            String envelope=NetClient.getText(CatalogDeliveryPackage.RELEASE_BASE+"catalog-latest/catalog.json",
                    Collections.emptyMap(),CatalogDeliveryPackage.ENVELOPE_LIMIT,this::cancelled);
            CatalogDeliveryPackage.Manifest m=CatalogDeliveryPackage.verify(envelope,System.currentTimeMillis());
            SearchArchive archive=SearchArchive.get(context);
            if(!archive.needsDelivery(m)){
                store.state("catalogUpdateResult","current");return Result.success();
            }
            if(store.remainingGeneralBytes(settings)<m.gzipBytes){
                store.state("catalogUpdateResult","quota");return Result.failure();
            }
            if(temp.getParentFile().getUsableSpace()<m.gzipBytes+2*m.dbBytes){
                store.state("catalogUpdateResult","space");return Result.failure();
            }
            download(m,temp);
            if(!archive.installSignedCatalog(temp,envelope,this::cancelled)&&archive.needsDelivery(m))
                throw new IOException("Catalog installation busy");
            store.state("catalogUpdateResult","updated");
            return Result.success();
        }catch(TransferReader.QuotaExceededException limit){
            store.state("catalogUpdateResult","quota");return Result.failure();
        }catch(Exception failure){
            store.state("catalogUpdateResult","failed");
            return !manual&&getRunAttemptCount()<2?Result.retry():Result.failure();
        }finally{
            NetClient.setBudget(previous);
            if(temp.exists()&&!temp.delete())android.util.Log.w("MusicUpdater","Catalog cache cleanup deferred");
            running=false;Store.uiChanged();
        }
    }
}
