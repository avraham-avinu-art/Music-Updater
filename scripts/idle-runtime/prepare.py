"""Prepare temporary measurement APKs. Never commit the modified app manifest."""
import argparse
import pathlib
import shutil

root = pathlib.Path(__file__).resolve().parents[2]
main = root / "app/src/main"
manifest = main / "AndroidManifest.xml"
app = main / "java/com/musicupdater/app/App.java"
probe = app.with_name("IdleProbeActivity.java")
parser = argparse.ArgumentParser()
parser.add_argument("variant", choices=["normal", "no-work"])
args = parser.parse_args()
if args.variant == "normal":
    shutil.copyfile(pathlib.Path(__file__).with_name("IdleProbeActivity.java"), probe)
    original = manifest.read_text()
    marker = '        <receiver android:name=".UpdatePause"'
    assert original.count(marker) == 1
    manifest.write_text(original.replace(marker,
        '        <activity android:name=".IdleProbeActivity" android:exported="true" />\n' + marker))
else:
    original = manifest.read_text()
    marker = '        <receiver android:name=".UpdatePause"'
    assert original.count(marker) == 1
    manifest.write_text(original.replace(marker, '''        <provider
            android:name="androidx.startup.InitializationProvider"
            android:authorities="${applicationId}.androidx-startup"
            android:exported="false"
            tools:node="merge">
            <meta-data android:name="androidx.work.WorkManagerInitializer" tools:node="remove" />
        </provider>
''' + marker))
    original = app.read_text()
    assert original.count("Scheduler.restore(this);") == 1
    app.write_text(original.replace("Scheduler.restore(this);", "// Disabled solely in the QA no-work APK."))
