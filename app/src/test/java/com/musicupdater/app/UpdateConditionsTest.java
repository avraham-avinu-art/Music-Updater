package com.musicupdater.app;

import android.os.BatteryManager;
import org.junit.Test;
import static org.junit.Assert.*;

public final class UpdateConditionsTest {
    @Test public void localIndexingBypassesNetworkAndChargingRestrictions() {
        assertEquals("", UpdateConditions.evaluate(false, false, false, false, false,
                false, true, true, true));
    }

    @Test public void absentRouteIsNotAcceptedFromStaleCapabilityFlags() {
        String reason = UpdateConditions.evaluate(false, true, true, true, false,
                true, false, false, false);
        assertTrue(reason.contains("אין חיבור לאינטרנט"));
    }

    @Test public void localOnlyWifiDoesNotQualifyAsInternet() {
        String reason = UpdateConditions.evaluate(true, false, true, true, false,
                true, true, false, false);
        assertTrue(reason.contains("אין חיבור לאינטרנט"));
    }

    @Test public void internetRouteNeedsNoSeparateValidationProbe() {
        assertEquals("", UpdateConditions.evaluate(true, true, true, true, false,
                true, true, false, false));
        assertEquals("", UpdateConditions.evaluate(true, true, true, false, true,
                true, true, false, false));
    }

    @Test public void meteredOrUnknownCostReportsCostRatherThanCharging() {
        String reason = UpdateConditions.evaluate(true, true, false, false, true,
                false, true, true, false);
        assertTrue(reason.contains("מוגבל בנפח"));
        assertFalse(reason.contains("טעינה"));
    }

    @Test public void unrestrictedNetworkChoiceStillHonorsCharging() {
        assertEquals("", UpdateConditions.evaluate(true, true, false, false, false,
                true, false, true, false));
        String reason = UpdateConditions.evaluate(true, true, false, false, false,
                false, false, true, false);
        assertTrue(reason.contains("לחבר את המכשיר למטען"));
    }

    @Test public void unmeteredCellularIsNotMistakenForWifiOrEthernet() {
        String reason = UpdateConditions.evaluate(true, true, true, false, false,
                true, true, false, false);
        assertTrue(reason.contains("Wi-Fi או כבל רשת"));
        assertFalse(reason.contains("מוגבל בנפח"));
    }

    @Test public void chargingConstraintCanBeDisabledIndependently() {
        assertEquals("", UpdateConditions.evaluate(true, true, true, false, true,
                false, true, false, false));
    }

    @Test public void pluggedFullAndActivelyChargingStatesAreAccepted() {
        assertTrue(UpdateConditions.isCharging(BatteryManager.BATTERY_STATUS_CHARGING, 0));
        assertTrue(UpdateConditions.isCharging(BatteryManager.BATTERY_STATUS_FULL, 0));
        assertTrue(UpdateConditions.isCharging(BatteryManager.BATTERY_STATUS_NOT_CHARGING,
                BatteryManager.BATTERY_PLUGGED_AC));
        assertTrue(UpdateConditions.isCharging(BatteryManager.BATTERY_STATUS_UNKNOWN,
                BatteryManager.BATTERY_PLUGGED_USB));
        assertFalse(UpdateConditions.isCharging(BatteryManager.BATTERY_STATUS_DISCHARGING, 0));
        assertFalse(UpdateConditions.isCharging(BatteryManager.BATTERY_STATUS_UNKNOWN, 0));
    }
}
