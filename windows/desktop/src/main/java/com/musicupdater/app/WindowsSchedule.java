package com.musicupdater.app;

import java.time.LocalDateTime;
import java.util.List;

/** Sunday is bit zero, as on Android. Hours follow the computer's local clock. */
record WindowsSchedule(int mask,int start,int end,int minutes) {
    static final List<Integer> PERIODS=List.of(30,60,120,240,1440);
    WindowsSchedule {
        if(mask<1||mask>127)mask=127;
        if(start<0||start>=96)start=0;
        if(end<0||end>=96)end=0;
        if(!PERIODS.contains(minutes))minutes=60;
    }
    boolean allows(LocalDateTime now){
        int slot=now.getHour()*4+now.getMinute()/15;
        if((mask & (1<<(now.getDayOfWeek().getValue()%7)))==0)return false;
        return start==end || (start<end ? slot>=start&&slot<end : slot>=start||slot<end);
    }
}
