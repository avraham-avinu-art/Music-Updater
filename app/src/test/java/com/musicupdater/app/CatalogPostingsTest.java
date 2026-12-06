package com.musicupdater.app;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public final class CatalogPostingsTest {
    @Test public void sortedUniqueNumbersRoundTripAcrossVarintBoundaries(){
        assertArrayEquals(new int[]{1,127,128,129,16384,25835,1000000,Integer.MAX_VALUE},
                CatalogPostings.decode(CatalogPostings.encode(Arrays.asList(25835,129,1,127,128,127,16384,1000000,Integer.MAX_VALUE))));
        assertArrayEquals(new int[0],CatalogPostings.decode(CatalogPostings.encode(Collections.emptyList())));
    }
    @Test public void replacingMembershipPreservesAllOtherNumbers(){
        byte[] before=CatalogPostings.encode(Arrays.asList(1,4,100,25835));
        byte[] after=CatalogPostings.replaceAndAppend(before,4,25836);
        assertArrayEquals(new int[]{1,100,25835,25836},CatalogPostings.decode(after));
        assertArrayEquals(new int[]{1,100,25835,25836,25837},CatalogPostings.decode(CatalogPostings.replaceAndAppend(after,7,25837)));
    }
    @Test(expected=IllegalArgumentException.class) public void rejectTruncatedPosting(){
        CatalogPostings.decode(new byte[]{(byte)128});
    }
    @Test(expected=IllegalArgumentException.class) public void rejectDuplicateNumber(){
        CatalogPostings.decode(new byte[]{1,0});
    }
    @Test(expected=IllegalArgumentException.class) public void rejectReusedSequence(){
        CatalogPostings.replaceAndAppend(CatalogPostings.encode(Arrays.asList(10,20)),10,20);
    }
}
