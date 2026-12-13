package com.musicupdater.app;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/** Keeps a bounded disk copy of a catalog so a validated unchanged response needs no body. */
final class CatalogCache {
    private static final long MAX_CACHE_BYTES = 16L * 1024 * 1024;
    private static final long MAX_VALIDATOR_AGE_MS = java.util.concurrent.TimeUnit.HOURS.toMillis(12);
    private final File directory;

    CatalogCache(File directory) { this.directory = directory; }

    String get(String url, Map<String, String> headers, int limit, BooleanSupplier cancelled) throws IOException {
        File entry = new File(directory, key(url, headers));
        Map<String, String> conditional = new HashMap<>(headers);
        // A live scan must revalidate at the origin, not accept a fresh-looking intermediary copy.
        conditional.put("Cache-Control", "no-cache, max-age=0");
        conditional.put("Pragma", "no-cache");
        long age = System.currentTimeMillis() - entry.lastModified();
        boolean driveListing = url.startsWith("https://drive.google.com/drive/folders/")
                || url.startsWith("https://www.googleapis.com/drive/v3/files?");
        if (!driveListing && age >= 0 && age < MAX_VALIDATOR_AGE_MS) try (DataInputStream input = new DataInputStream(new FileInputStream(entry))) {
            String tag = input.readUTF(), modified = input.readUTF();
            if (!tag.isEmpty()) conditional.put("If-None-Match", tag);
            if (!modified.isEmpty()) conditional.put("If-Modified-Since", modified);
        } catch (IOException ignored) { /* The first request or an evicted entry needs a full response. */ }
        NetClient.CatalogResponse response = NetClient.getCatalog(url, conditional, limit, cancelled, true);
        if (response.text == null) {
            try (DataInputStream input = new DataInputStream(new FileInputStream(entry))) {
                input.readUTF();
                input.readUTF();
                int length = input.readInt();
                if (length < 0 || length > limit) throw new IOException("Invalid cached catalog size");
                byte[] bytes = new byte[length];
                input.readFully(bytes);
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (IOException invalid) {
                conditional.remove("If-None-Match"); conditional.remove("If-Modified-Since");
                response = NetClient.getCatalog(url, conditional, limit, cancelled, true);
            }
        }
        if (!driveListing && response.cacheable && (!response.tag.isEmpty() || !response.modified.isEmpty())) save(entry, response);
        else if (entry.isFile()) entry.delete();
        return response.text;
    }

    private void save(File entry, NetClient.CatalogResponse response) {
        File temporary = null;
        try {
            if (!directory.isDirectory() && !directory.mkdirs()) return;
            temporary = File.createTempFile("catalog-", ".tmp", directory);
            byte[] bytes = response.text.getBytes(StandardCharsets.UTF_8);
            try (DataOutputStream output = new DataOutputStream(new FileOutputStream(temporary))) {
                output.writeUTF(response.tag);
                output.writeUTF(response.modified);
                output.writeInt(bytes.length);
                output.write(bytes);
            }
            Files.move(temporary.toPath(), entry.toPath(), StandardCopyOption.REPLACE_EXISTING);
            File[] files = directory.listFiles(file -> file.getName().endsWith(".cache"));
            if (files == null) return;
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
            long size = 0;
            for (File file : files) if ((size += file.length()) > MAX_CACHE_BYTES) file.delete();
        } catch (IOException ignored) {
            // Cache storage is optional. A valid network response still enters the catalog.
        } finally {
            if (temporary != null && temporary.isFile()) temporary.delete();
        }
    }

    private static String key(String url, Map<String, String> headers) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            digest.update(url.getBytes(StandardCharsets.UTF_8));
            for (Map.Entry<String, String> header : new TreeMap<>(headers).entrySet()) {
                digest.update((byte) 0);
                digest.update(header.getKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(header.getValue().getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder result = new StringBuilder();
            for (byte value : digest.digest()) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            return result.append(".cache").toString();
        } catch (java.security.NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }
}
