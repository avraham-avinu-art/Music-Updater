package com.musicupdater.app;

import org.junit.Test;
import static org.junit.Assert.*;

public final class NetworkRulesTest {
    @Test public void unmeteredWifiAndDesktopEthernetAreAccepted() {
        assertTrue(CoreRules.networkAllowed(true, true, true, true, false));
        assertTrue(CoreRules.networkAllowed(true, true, true, false, true));
    }
    @Test public void meteredOrUnknownCostStillWaitsInRestrictedMode() {
        assertFalse(CoreRules.networkAllowed(true, true, false, true, false));
        assertFalse(CoreRules.networkAllowed(true, true, false, false, true));
    }
    @Test public void CellularRequiresTheUnrestrictedChoice() {
        assertFalse(CoreRules.networkAllowed(true, true, true, false, false));
        assertTrue(CoreRules.networkAllowed(false, true, false, false, false));
    }
    @Test public void noInternetNeverQualifiesEvenWithAWiredLink() {
        assertFalse(CoreRules.networkAllowed(true, false, true, false, true));
        assertFalse(CoreRules.networkAllowed(false, false, true, true, false));
    }
}
