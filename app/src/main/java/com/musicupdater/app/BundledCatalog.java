package com.musicupdater.app;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Immutable public source responses used with the same parsers as live responses. */
final class BundledCatalog implements AutoCloseable {
    private final ZipFile zip;
    BundledCatalog(Context context) throws IOException {
        String name = "historical-20261203.zip";
        File file = new File(context.getCacheDir(), name);
        if (!file.exists()) {
            File temp = File.createTempFile("historical-", ".zip", context.getCacheDir());
            try (InputStream input = context.getAssets().open(name)) {
                Files.copy(input, temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } finally { temp.delete(); }
        }
        zip = new ZipFile(file);
    }
    String read(String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) return null;
        try (InputStream input = zip.getInputStream(entry)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = input.read(buffer)) != -1) bytes.write(buffer, 0, n);
            return bytes.toString(StandardCharsets.UTF_8.name());
        }
    }
    @Override public void close() throws IOException { zip.close(); }
}
