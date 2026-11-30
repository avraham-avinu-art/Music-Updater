# Local app assets call this explicitly exposed bridge; keep its public annotated methods.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
# WorkManager reconstructs workers by class name after process restarts.
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
