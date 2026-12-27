package com.musicupdater.app;

import java.util.Collection;

/** Titles belong to independent snapshots. Two captures of one query must coexist. */
final class SavedSearches {
    private SavedSearches() {}
    static String title(String value){
        return value==null?"":value.replace('\n',' ').replace('\r',' ').trim();
    }
    static String suggestion(String label,Collection<String> existing){
        String base=title(label),candidate=base;
        for(int copy=2;existing.contains(candidate);copy++)candidate=base+" ("+copy+")";
        return candidate;
    }
}
