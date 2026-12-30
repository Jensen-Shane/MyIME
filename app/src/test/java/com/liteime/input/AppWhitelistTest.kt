package com.liteime.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppWhitelistTest {

    private val list = setOf("com.fct.tc4", "moe.n4tsu.ash")

    @Test
    fun matchesExactPackageWhenEnabled() {
        assertTrue(AppWhitelist.isWhitelisted("com.fct.tc4", true, list))
        assertTrue(AppWhitelist.isWhitelisted("moe.n4tsu.ash", true, list))
    }

    @Test
    fun doesNotMatchOtherPackages() {
        assertFalse(AppWhitelist.isWhitelisted("com.tencent.mm", true, list))
        assertFalse(AppWhitelist.isWhitelisted("com.fct.tc4.extra", true, list))
        assertFalse(AppWhitelist.isWhitelisted("", true, list))
        assertFalse(AppWhitelist.isWhitelisted(null, true, list))
    }

    @Test
    fun masterSwitchOffFallsBackToNormalForEveryone() {
        assertFalse(AppWhitelist.isWhitelisted("com.fct.tc4", false, list))
        assertFalse(AppWhitelist.shouldShowRawKeyboard("com.fct.tc4", false, list, emptySet()))
    }

    @Test
    fun emptyWhitelistMatchesNothing() {
        assertFalse(AppWhitelist.isWhitelisted("com.fct.tc4", true, emptySet()))
    }

    @Test
    fun rawKeyboardDefaultsOnForWhitelistedApps() {
        assertTrue(AppWhitelist.shouldShowRawKeyboard("com.fct.tc4", true, list, emptySet()))
        assertTrue(AppWhitelist.shouldShowRawKeyboard("moe.n4tsu.ash", true, list, emptySet()))
    }

    @Test
    fun rawKeyboardCanBeDisabledPerApp() {
        val rawOff = setOf("moe.n4tsu.ash")
        assertTrue(AppWhitelist.shouldShowRawKeyboard("com.fct.tc4", true, list, rawOff))
        assertFalse(AppWhitelist.shouldShowRawKeyboard("moe.n4tsu.ash", true, list, rawOff))
    }

    @Test
    fun rawKeyboardNeverShownOutsideWhitelist() {
        assertFalse(AppWhitelist.shouldShowRawKeyboard("com.tencent.mm", true, list, emptySet()))
        assertFalse(AppWhitelist.shouldShowRawKeyboard(null, true, list, emptySet()))
    }

    @Test
    fun snapshotDelegatesToSameRules() {
        val snap = WhitelistSnapshot(enabled = true, packages = list, rawOff = setOf("moe.n4tsu.ash"))
        assertTrue(snap.isWhitelisted("com.fct.tc4"))
        assertTrue(snap.showRawKeyboard("com.fct.tc4"))
        assertTrue(snap.isWhitelisted("moe.n4tsu.ash"))
        assertFalse(snap.showRawKeyboard("moe.n4tsu.ash"))
        assertFalse(snap.isWhitelisted("com.android.settings"))
        assertFalse(snap.showRawKeyboard("com.android.settings"))
    }

    @Test
    fun snapshotDefaultsAreSafe() {
        val snap = WhitelistSnapshot()
        assertEquals(true, snap.enabled)
        assertTrue(snap.packages.isEmpty())
        assertFalse(snap.isWhitelisted("com.fct.tc4"))
    }
}