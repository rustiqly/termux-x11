package com.termux.x11;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import android.preference.PreferenceManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Starts the real application without requiring another installed host package. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = LorieApp.class)
public class LorieAppTest {
    @Test
    public void initializesPreferencesOfInstalledApplication() {
        LorieApp app = (LorieApp) RuntimeEnvironment.getApplication();

        assertEquals(app.getPackageName(), app.getApplicationInfo().packageName);
        assertSame(PreferenceManager.getDefaultSharedPreferences(app), app.builtInPrefs.get());
        assertSame(app.getSharedPreferences("secondary", 0), app.secondaryPrefs.get());
    }
}
