package com.foldlink.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemverTest {

    @Test
    fun `parses standard and v-prefixed versions`() {
        assertEquals(Semver(5, 3, 0), Semver.parse("5.3.0"))
        assertEquals(Semver(5, 4, 0), Semver.parse("v5.4.0"))
        assertEquals(Semver(5, 4, 0), Semver.parse(" V5.4.0 "))
        assertEquals(Semver(6, 0, 0), Semver.parse("v6"))
        assertEquals(Semver(5, 4, 0), Semver.parse("5.4"))
        assertEquals(Semver(5, 4, 1, "beta.1"), Semver.parse("v5.4.1-beta.1+build31"))
    }

    @Test
    fun `returns null for invalid version strings`() {
        assertNull(Semver.parse(""))
        assertNull(Semver.parse("v"))
        assertNull(Semver.parse("latest"))
        assertNull(Semver.parse("5.4.0.1"))
        assertNull(Semver.parse("5.x.0"))
    }

    @Test
    fun `compares versions and pre-releases accurately`() {
        assertTrue(Semver.isNewerVersion("v5.4.0", "5.3.0"))
        assertTrue(Semver.isNewerVersion("v5.3.1", "5.3.0"))
        assertTrue(Semver.isNewerVersion("v6.0.0", "5.9.9"))
        assertFalse(Semver.isNewerVersion("v5.3.0", "5.3.0"))
        assertFalse(Semver.isNewerVersion("v5.2.9", "5.3.0"))

        // Pre-release has lower precedence than normal release of same version
        assertFalse(Semver.isNewerVersion("v5.3.0-rc.1", "5.3.0"))
        assertTrue(Semver.isNewerVersion("v5.3.0", "5.3.0-rc.1"))
        assertTrue(Semver.isNewerVersion("v5.4.0-alpha.2", "v5.4.0-alpha.1"))
    }
}
