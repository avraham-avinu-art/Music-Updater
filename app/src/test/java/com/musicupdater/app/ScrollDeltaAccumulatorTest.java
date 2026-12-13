package com.musicupdater.app;

import org.junit.Test;
import static org.junit.Assert.*;

public final class ScrollDeltaAccumulatorTest {
    @Test public void finePacketsEqualOneWheelNotchInBothDirections(){
        for(float factor:new float[]{24f,48f,64f,80f,112f,240f}){
            ScrollDeltaAccumulator a=new ScrollDeltaAccumulator();
            int total=0;
            for(int i=0;i<120;i++)total+=a.add(factor/120f);
            assertEquals(Math.round(factor),total);
            for(int i=0;i<120;i++)total+=a.add(-factor/120f);
            assertEquals(0,total);
        }
    }
    @Test public void tinyReversalAndNewTargetDoNotAccumulatePhantomMotion(){
        ScrollDeltaAccumulator a=new ScrollDeltaAccumulator();
        assertEquals(0,a.add(.24f));assertEquals(0,a.add(-.24f));
        assertEquals(0,a.add(.4f));a.reset();
        assertEquals(0,a.add(.4f));assertEquals(1,a.add(.4f));
        assertEquals(0,a.add(Float.NaN));assertEquals(0,a.add(Float.POSITIVE_INFINITY));
    }
    @Test public void historyDistanceAndMomentumArePreserved(){
        ScrollDeltaAccumulator a=new ScrollDeltaAccumulator();
        int total=0;
        for(float x:new float[]{20,12,6,3,1,.5f,.25f,.125f})total+=a.add(x);
        assertEquals(Math.round(42.875f),total);
        assertEquals(10000,a.add(100000f));
        a.reset();assertEquals(-10000,a.add(-100000f));
    }
}
