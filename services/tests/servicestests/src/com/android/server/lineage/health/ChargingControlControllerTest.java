/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.lineage.health;

import static com.android.internal.lineage.health.HealthInterface.MODE_AUTO;
import static com.android.internal.lineage.health.HealthInterface.MODE_LIMIT;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.test.mock.MockContentResolver;

import androidx.test.filters.SmallTest;
import androidx.test.runner.AndroidJUnit4;

import com.android.internal.R;
import com.android.internal.util.test.FakeSettingsProvider;
import com.android.server.lineage.health.ccprovider.Deadline;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.PrintWriter;
import java.io.StringWriter;

import vendor.lineage.health.ChargingControlSupportedMode;
import vendor.lineage.health.IChargingControl;

@SmallTest
@RunWith(AndroidJUnit4.class)
public class ChargingControlControllerTest {
    private Context mContext;

    @Before
    public void setUp() {
        Settings.System.clearProviderForTest();
        mContext = mock(Context.class);
        final MockContentResolver resolver = new MockContentResolver(mContext);
        resolver.addProvider(Settings.AUTHORITY, new FakeSettingsProvider());
        when(mContext.getContentResolver()).thenReturn(resolver);
        final Resources resources = mock(Resources.class);
        when(resources.getInteger(R.integer.config_defaultChargingControlMode))
                .thenReturn(MODE_LIMIT);
        when(mContext.getResources()).thenReturn(resources);
    }

    @After
    public void tearDown() {
        Settings.System.clearProviderForTest();
    }

    @Test
    public void declaredHalWithoutControlModesDoesNotAdvertiseChargingControl() throws Exception {
        final ChargingControlController controller = controllerWithModes(0);

        assertFalse(controller.isSupported());
        assertFalse(controller.setMode(MODE_AUTO));
    }

    @Test
    public void bypassAloneDoesNotAdvertiseChargingControlOrFineGrainedSettings() throws Exception {
        final ChargingControlController controller =
                controllerWithModes(ChargingControlSupportedMode.BYPASS);

        assertFalse(controller.isSupported());
        assertFalse(controller.isChargingModeSupported(ChargingControlSupportedMode.BYPASS));
    }

    @Test
    public void missingHalDoesNotAllowChangesToTheChargingMode() {
        final ChargingControlController controller = new ChargingControlController(
                mContext, new Handler(Looper.getMainLooper()), null);

        assertFalse(controller.isSupported());
        assertFalse(controller.setMode(MODE_LIMIT));
    }

    @Test
    public void unsupportedControllerDoesNotAllowSettingsChanges() throws Exception {
        final ChargingControlController controller = controllerWithModes(0);

        assertFalse(controller.setEnabled(true));
        assertFalse(controller.setLimit(80));
        assertFalse(controller.setStartTime(3600));
        assertFalse(controller.setTargetTime(7200));
        assertFalse(controller.reset());
    }

    @Test
    public void lateCapabilityChangeDoesNotPartiallyInitializeController() throws Exception {
        final IChargingControl hal = mock(IChargingControl.class);
        final ChargingControlController controller = new ChargingControlController(
                mContext, new Handler(Looper.getMainLooper()), hal);

        when(hal.getSupportedMode()).thenReturn(ChargingControlSupportedMode.TOGGLE);

        assertFalse(controller.setMode(MODE_LIMIT));
        assertFalse(controller.isSupported());
    }

    @Test
    public void deadlineOnlyHalUsesCompatibleDefaultAndRetainsProviderOnRejectedMode()
            throws Exception {
        final ChargingControlController controller =
                controllerWithModes(ChargingControlSupportedMode.DEADLINE);
        assertEquals(MODE_AUTO, controller.getMode());
        assertFalse(controller.setMode(MODE_LIMIT));

        assertTrue(controller.isSupported());
        assertEquals(MODE_AUTO, controller.getMode());
        final StringWriter dump = new StringWriter();
        controller.dump(new PrintWriter(dump));
        assertTrue(dump.toString().contains("Provider: " + Deadline.class.getName()));
    }

    @Test
    public void toggleHalRetainsTheConfiguredLimitMode() throws Exception {
        final ChargingControlController controller =
                controllerWithModes(ChargingControlSupportedMode.TOGGLE);

        assertTrue(controller.isSupported());
        assertEquals(MODE_LIMIT, controller.getMode());
    }

    private ChargingControlController controllerWithModes(int modes) throws Exception {
        final IChargingControl hal = mock(IChargingControl.class);
        when(hal.getSupportedMode()).thenReturn(modes);
        return new ChargingControlController(mContext, new Handler(Looper.getMainLooper()), hal);
    }
}
