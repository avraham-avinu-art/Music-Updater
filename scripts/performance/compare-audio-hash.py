#!/usr/bin/env python3
"""Compare the exact released AudioHasher source against the working revision.
Host-JVM microbenchmark only; Android/SAF and end-to-end measurements are separate.
Fixtures contain synthetic MPEG headers and bytes, never recordings."""
import pathlib
import re
import subprocess
import tempfile

BASE = "462edfb65a2b026116c01c4f1da067f46d529df1"
ROOT = pathlib.Path(__file__).resolve().parents[2]
REL = "app/src/main/java/com/musicupdater/app/AudioHasher.java"
old = subprocess.check_output(["git", "show", BASE + ":" + REL], cwd=ROOT, text=True)
new = (ROOT / REL).read_text(encoding="utf-8")
old = re.sub(r"\bAudioHasher\b", "BaselineAudioHasher", old)
messages = sorted(set(re.findall(r"\bAppText\.(\w+)", old + new)))
harness = r'''
package com.musicupdater.app;
import java.io.*;
import java.nio.file.*;
import java.util.*;

public class Compare {
    static byte[] frames(int count) {
        byte[] bytes = new byte[count*417];
        Arrays.fill(bytes, (byte)0x35);
        for(int p=0;p<bytes.length;p+=417){
            bytes[p]=(byte)0xff;bytes[p+1]=(byte)0xfb;bytes[p+2]=(byte)0x90;bytes[p+3]=0;
        }
        return bytes;
    }
    static void identical(File f) throws Exception {
        BaselineAudioHasher.Hashes a=BaselineAudioHasher.hash(f,()->false);
        AudioHasher.Hashes b=AudioHasher.hash(f,()->false);
        if(!a.fullSha256.equals(b.fullSha256)||!a.audioSha256.equals(b.audioSha256)
           ||!a.md5.equals(b.md5)||!a.mime.equals(b.mime)||!a.extension.equals(b.extension)||a.size!=b.size)
            throw new AssertionError("Hash/format mismatch: "+f.getName());
    }
    static long time(File f, boolean baseline) throws Exception {
        long start=System.nanoTime();
        if(baseline) BaselineAudioHasher.hash(f,()->false);else AudioHasher.hash(f,()->false);
        return System.nanoTime()-start;
    }
    public static void main(String[] args) throws Exception {
        File dir=new File(args[0]);
        byte[] audio=frames(40000);
        File plain=new File(dir,"plain.mp3");
        Files.write(plain.toPath(),audio);
        File tagged=new File(dir,"tagged.mp3");
        try(OutputStream out=new FileOutputStream(tagged)){
            out.write(new byte[]{'I','D','3',3,0,0,0,0,0,32});
            out.write(new byte[32]);out.write(audio);
            byte[] tail=new byte[128];tail[0]='T';tail[1]='A';tail[2]='G';out.write(tail);
        }
        File flac=new File(dir,"fixture.flac");
        try(OutputStream out=new FileOutputStream(flac)){out.write(new byte[]{'f','L','a','C'});out.write(audio);}
        for(File f:new File[]{plain,tagged,flac}){
            identical(f);
            for(int i=0;i<3;i++){time(f,true);time(f,false);}
            long[] baseline=new long[9],candidate=new long[9];
            for(int i=0;i<9;i++){
                if(i%2==0){baseline[i]=time(f,true);candidate[i]=time(f,false);}
                else{candidate[i]=time(f,false);baseline[i]=time(f,true);}
            }
            Arrays.sort(baseline);Arrays.sort(candidate);
            System.out.printf(Locale.ROOT,"%s bytes=%d identity=PASS baseline_median_ms=%.3f candidate_median_ms=%.3f speedup=%.3fx%n",
                    f.getName(),f.length(),baseline[4]/1e6,candidate[4]/1e6,(double)baseline[4]/candidate[4]);
        }
    }
}
'''
with tempfile.TemporaryDirectory(prefix="music-updater-hash-") as d:
    p = pathlib.Path(d)
    sources = {
        "BaselineAudioHasher.java": old,
        "AudioHasher.java": new,
        "Compare.java": harness,
        "AppText.java": "package com.musicupdater.app; class AppText {" + "".join('static final String '+m+' = "'+m+'";' for m in messages) + "}",
        "DownloadFailurePolicy.java": "package com.musicupdater.app; class DownloadFailurePolicy { static class TechnicalException extends java.io.IOException { TechnicalException(String m){super(m);} } }",
        "UserMessage.java": "package com.musicupdater.app; class UserMessage { static class Technical extends DownloadFailurePolicy.TechnicalException { Technical(String k,String m){super(m);} } }",
    }
    for name, content in sources.items():
        (p / name).write_text(content, encoding="utf-8")
    subprocess.run(["javac","-encoding","UTF-8","-d",d,*[str(p/name) for name in sources]], check=True)
    print("Released baseline:", BASE, flush=True)
    subprocess.run(["java","-cp",d,"com.musicupdater.app.Compare",d], check=True)
