package com.musicupdater.app;

import java.io.*;
import java.net.*;
import java.security.GeneralSecurityException;
import javax.net.ssl.SSLException;

final class WindowsNetwork {
    private WindowsNetwork(){}
    static String problem(Throwable failure,String fallback){
        for(Throwable cause=failure;cause!=null;cause=cause.getCause()){
            if(cause instanceof SSLException)return "tls_error";
            if(cause instanceof UnknownHostException)return "dns_error";
            if(cause instanceof SocketTimeoutException)return "timeout_error";
            if(cause instanceof ConnectException||cause instanceof NoRouteToHostException)return "connect_error";
            if(cause instanceof GeneralSecurityException)return "signature_error";
            if(cause instanceof org.json.JSONException)return "response_error";
            if(cause instanceof IOException && cause.getMessage()!=null){
                String message=cause.getMessage();
                if(message.equals("HTTP 407"))return "proxy_error";
                if(message.equals("HTTP 403")||message.equals("HTTP 451"))return "blocked_error";
                if(message.startsWith("HTTP "))return "server_error";
            }
        }
        return fallback;
    }
}
