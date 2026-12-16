package com.musicupdater.app;

import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Only speculative UI reads may be abandoned. Sync, queue and migration
 * workers never inherit the UI executor's page generation. */
final class PageRead {
    private static final ThreadLocal<BooleanSupplier> stale=new ThreadLocal<>();
    private PageRead(){}
    static void begin(BooleanSupplier changed){stale.set(changed);}
    static void end(){stale.remove();}
    static void checkpoint(){
        BooleanSupplier changed=stale.get();
        if(changed!=null&&changed.getAsBoolean())throw new CancellationException("Page superseded");
    }
}
