package com.musicupdater.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The host and Android read the same resource. Nothing here identifies a particular song. */
final class CatalogData {
    private CatalogData() {}
    static final List<String[]> SPELLINGS = read("spellings", 2);
    static final List<String[]> FORMS = read("aliases", 2);
    static final List<String[]> INITIALS = read("initials", 2);
    static final List<String[]> EXCLUDED_PLACEHOLDERS = read("excluded-placeholders", 2);
    static final List<String[]> EXCLUSIONS = read("excluded", 3);
    static final List<String[]> NAMES = read("names", 6);

    private static List<String[]> read(String name, int minimum) {
        List<String[]> rows = new ArrayList<>();
        if(BuildConfig.PERSONAL_EDITION && (name.startsWith("excluded") || name.equals("names")))return rows;
        String path = "/music-catalog/" + name + ".tsv";
        InputStream input = CatalogData.class.getResourceAsStream(path);
        if (input == null) throw new IllegalStateException("Missing " + path);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] fields = line.split("\\t", -1);
                if (fields.length < minimum) throw new IOException("Invalid catalog row");
                rows.add(fields);
            }
        } catch (IOException error) {
            throw new IllegalStateException(path, error);
        }
        return java.util.Collections.unmodifiableList(rows);
    }
}
