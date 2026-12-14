package com.musicupdater.app;

import java.util.Collections;

/** Admission is conservative; final checks execute serially against current evidence. */
final class ParallelDownloadPolicy {
    private ParallelDownloadPolicy(){}
    static boolean validCount(Object value){
        if(!(value instanceof Number))return false;
        double n=((Number)value).doubleValue();return n==1||n==2;
    }
    static boolean fits(long first,long second,long remaining){
        return first>0&&second>0&&first<=ResumePolicy.MAX_FILE&&second<=ResumePolicy.MAX_FILE
                &&remaining>=first&&remaining-first>=second;
    }
    static boolean canPair(Song first,Song second,long firstLength,long remaining){
        if(first==null||second==null||!fits(firstLength,second.size,remaining)
                ||first.id.equals(second.id)||first.url.equals(second.url)
                ||!Collections.disjoint(UpdateQueue.exactKeys(first),UpdateQueue.exactKeys(second)))return false;
        String group=PreparedDuplicates.group(first,false);
        if(!group.isEmpty()&&group.equals(PreparedDuplicates.group(second,false)))return false;
        if(CatalogDuplicateMatch.compatible(first,CatalogAnalysis.profile(first),second,CatalogAnalysis.profile(second)))return false;
        return !MusicIdentity.suspectedEvidenceMatch(
                MusicIdentity.evidenceProfiles(first.title,first.artist,first.album,"","","",first.identityFilename()),
                MusicIdentity.evidenceProfiles(second.title,second.artist,second.album,"","","",second.identityFilename()));
    }
    static String identity(Song song){
        return PreparedDuplicates.basis(song)+"|"+song.resourceKey+"|"+song.mime+"|"+song.sizeLowerBound+"|"+song.sizeEstimate;
    }
}
