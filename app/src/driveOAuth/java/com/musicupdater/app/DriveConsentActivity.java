package com.musicupdater.app;

import android.accounts.AccountManager;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;

public final class DriveConsentActivity extends Activity {
    private static final int CHOOSE=1, CONSENT=2;
    private String name;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if(!BuildConfig.DRIVE_OAUTH){finish();return;}
        if(state!=null){
            name=state.getString("account");
            if(state.getBoolean("authorizing"))authorize();
            return;
        }
        try{
            startActivityForResult(AccountManager.newChooseAccountIntent(null,null,
                    new String[]{"com.google"},null,null,null,null),CHOOSE);
        }catch(RuntimeException unavailable){failed();}
    }

    private boolean authorizing;
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("account",name);
        state.putBoolean("authorizing",authorizing);
        super.onSaveInstanceState(state);
    }

    private void authorize() {
        authorizing=true;
        try{
            Identity.getAuthorizationClient(this).authorize(DriveOAuth.request(name))
                    .addOnCompleteListener(task->{
                        if(isFinishing()||isDestroyed()||isChangingConfigurations())return;
                        authorizing=false;
                        if(!task.isSuccessful()){failed();return;}
                        AuthorizationResult result=task.getResult();
                        if(!result.hasResolution()){accept(result);return;}
                        try{
                            startIntentSenderForResult(result.getPendingIntent().getIntentSender(),CONSENT,null,0,0,0);
                        }catch(Exception unavailable){failed();}
                    });
        }catch(RuntimeException unavailable){failed();}
    }

    @Override protected void onActivityResult(int request,int code,Intent data) {
        super.onActivityResult(request,code,data);
        if(code!=RESULT_OK || data==null){finish();return;}
        if(request==CHOOSE){
            name=data.getStringExtra(AccountManager.KEY_ACCOUNT_NAME);
            if(name==null || name.isEmpty() || !"com.google".equals(data.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE))){
                failed();return;
            }
            authorize();
        }else if(request==CONSENT){
            try{accept(Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data));}
            catch(Exception unavailable){failed();}
        }else finish();
    }

    private void accept(AuthorizationResult result) {
        String folder=getIntent().getStringExtra("folder");
        if(name!=null && DriveOAuth.granted(result)){
            for(DriveSource source:AppSettings.load(this).effectiveDriveSources()){
                if(!source.id.equals(folder))continue;
                verifyFolder(source,result.getAccessToken());
                return;
            }
        }
        failed();
    }

    private volatile boolean stopped;
    @Override protected void onDestroy(){
        stopped=true;
        super.onDestroy();
    }

    private void verifyFolder(DriveSource source,String token) {
        authorizing=true;
        android.widget.TextView status=new android.widget.TextView(this);
        status.setGravity(android.view.Gravity.CENTER);
        status.setText(AppText.drive_account_check);
        setContentView(status);
        new Thread(()->{
            java.util.Map<String,String> headers=new java.util.HashMap<>();
            headers.put("Authorization","Bearer "+token);
            if(!source.resourceKey().isEmpty())
                headers.put("X-Goog-Drive-Resource-Keys",source.folderId()+"/"+source.resourceKey());
            String failure=null;
            try{
                String json=NetClient.getText(DriveAccess.folderUrl(source),headers,65536,()->stopped);
                if(!DriveAccess.readable(source,new org.json.JSONObject(json)))failure=AppText.drive_account_denied;
            }catch(NetClient.HttpFailure e){
                failure=e.status==404?AppText.drive_account_denied:AppText.drive_account_error;
            }catch(Exception unavailable){failure=AppText.drive_account_error;}
            String error=failure;
            runOnUiThread(()->{
                if(stopped||isFinishing()||isChangingConfigurations())return;
                if(error==null){
                    DriveAccess.bind(this,source.id,name);
                    setResult(RESULT_OK);
                }
                Toast.makeText(this,error==null?AppText.drive_account_connected:error,Toast.LENGTH_LONG).show();
                finish();
            });
        },"drive-folder-access").start();
    }

    private void failed() {
        Toast.makeText(this,AppText.drive_account_error,Toast.LENGTH_LONG).show();
        finish();
    }
}
