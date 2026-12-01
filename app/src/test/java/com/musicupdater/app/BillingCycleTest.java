package com.musicupdater.app;
import org.junit.Test;
import java.time.LocalDate;
import static org.junit.Assert.assertEquals;
public class BillingCycleTest {
 @Test public void usesGregorianRenewalDay() { assertEquals(LocalDate.of(2026,10,15), AppSettings.quotaCycleStart(LocalDate.of(2026,11,14),15)); assertEquals(LocalDate.of(2026,11,15), AppSettings.quotaCycleStart(LocalDate.of(2026,11,15),15)); }
 @Test public void handlesShortMonthsAndLeapYears() { assertEquals(LocalDate.of(2026,2,28), AppSettings.quotaCycleStart(LocalDate.of(2026,2,28),31)); assertEquals(LocalDate.of(2028,2,29), AppSettings.quotaCycleStart(LocalDate.of(2028,3,1),31)); }
 @Test public void januaryCrossesYear() { assertEquals(LocalDate.of(2026,12,20), AppSettings.quotaCycleStart(LocalDate.of(2027,1,2),20)); }
}
