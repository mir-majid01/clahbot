package com.clahbot.data

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsStoreTest {

    private fun store(prefs: SharedPreferences): SettingsStore =
        ReflectionHelpers.callConstructor(
            SettingsStore::class.java,
            ReflectionHelpers.ClassParameter.from(SharedPreferences::class.java, prefs)
        )

    @Test
    fun aChangedSettingSurvivesARelaunch() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("settings_store_test", Context.MODE_PRIVATE)

        val first = store(prefs)
        assertTrue("haptics default on", first.settings.value.hapticFeedback)

        first.update { it.copy(hapticFeedback = false) }
        assertFalse(first.settings.value.hapticFeedback)

        // A fresh instance over the same preferences is what a relaunch reads.
        val relaunched = store(prefs)
        assertFalse(
            "a changed setting has to survive closing and reopening the app",
            relaunched.settings.value.hapticFeedback
        )

        relaunched.update { it.copy(hapticFeedback = true) }
        assertTrue(store(prefs).settings.value.hapticFeedback)
    }

    @Test
    fun optionalModulesAreOffByDefault() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("settings_store_modules_test", Context.MODE_PRIVATE)

        val settings = store(prefs).settings.value

        assertFalse("Village Planner must be opt-in", settings.villagePlannerEnabled)
        assertFalse("Screen Rules must be opt-in", settings.screenRulesEnabled)
        assertFalse("Image Triggers must be opt-in", settings.imageTriggersEnabled)
    }

    @Test
    fun enablingAModulePersistsWithoutTouchingOtherSettings() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("settings_store_modules_test", Context.MODE_PRIVATE)

        val first = store(prefs)
        first.update {
            it.copy(
                villagePlannerEnabled = true,
                screenRulesEnabled = true,
                imageTriggersEnabled = true,
                hapticFeedback = false,
            )
        }

        val relaunched = store(prefs).settings.value
        assertTrue(relaunched.villagePlannerEnabled)
        assertTrue(relaunched.screenRulesEnabled)
        assertTrue(relaunched.imageTriggersEnabled)
        assertFalse("an unrelated setting must not be reset", relaunched.hapticFeedback)
    }

    @Test
    fun disablingAModuleKeepsTheOtherModules() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("settings_store_modules_test", Context.MODE_PRIVATE)

        val first = store(prefs)
        first.update {
            it.copy(
                villagePlannerEnabled = true,
                screenRulesEnabled = true,
                imageTriggersEnabled = true,
            )
        }
        first.update { it.copy(screenRulesEnabled = false) }

        val relaunched = store(prefs).settings.value
        assertTrue(relaunched.villagePlannerEnabled)
        assertFalse(relaunched.screenRulesEnabled)
        assertTrue(relaunched.imageTriggersEnabled)
    }
}
