package com.musicupdater.app;

import android.accounts.Account;
import android.content.Context;
import com.google.android.gms.auth.api.identity.*;
import com.google.android.gms.common.api.Scope;
import com.google.android.gms.tasks.Tasks;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;

final class DriveOAuth {
    private static final String READ = "https://www.googleapis.com/auth/drive.readonly";
    static AuthorizationRequest request(String name) {
        return AuthorizationRequest.builder().setAccount(new Account(name,"com.google"))
                .setRequestedScopes(Collections.singletonList(new Scope(READ))).build();
    }

    static boolean granted(AuthorizationResult result) {
        return result!=null && !result.hasResolution() && result.getGrantedScopes().contains(READ)
                && result.getAccessToken()!=null && !result.getAccessToken().isEmpty();
    }

    // Worker threads only. Never launch consent or persist a bearer token here.
    static String authorization(Context context,String folder) throws IOException {
        String name=DriveAccess.account(context,folder);
        if(BuildConfig.DRIVE_OAUTH && !name.isEmpty())try {
            AuthorizationResult result=Tasks.await(Identity.getAuthorizationClient(context)
                    .authorize(request(name)),15,TimeUnit.SECONDS);
            if(granted(result) && name.equals(DriveAccess.account(context,folder)))return "Bearer "+result.getAccessToken();
        } catch(InterruptedException stop) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException();
        } catch(java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException | RuntimeException unavailable) {
            throw new IOException(AppText.drive_account_error);
        }
        throw new IOException(AppText.drive_account_error);
    }

}
