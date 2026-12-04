package dev.yazin.keyboard.engine.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseVersionTest {
    @Test fun theVersionIsTheFirstDottedNumberOfTheTitle() {
        assertEquals("0.14.0", ReleaseVersion.findIn("0.14.0 (Build 44, 2026-12-02 23:20 CET)"))
        assertEquals("1.2.3", ReleaseVersion.findIn("My Board 1.2.3 (build 7)"))
        assertNull(ReleaseVersion.findIn("Build 44"))
        assertNull(ReleaseVersion.findIn(null))
    }

    @Test fun versionsCompareAsNumbersSegmentBySegment() {
        assertTrue(ReleaseVersion.isNewer("0.10.0", "0.9.9")) // not as text
        assertTrue(ReleaseVersion.isNewer("0.14.1", "0.14.0"))
        assertFalse(ReleaseVersion.isNewer("0.14.0", "0.14.0"))
        assertFalse(ReleaseVersion.isNewer("0.13.9", "0.14.0"))
        assertFalse(ReleaseVersion.isNewer("1.0", "1.0.0")) // a missing segment is 0
        assertTrue(ReleaseVersion.isNewer("1.0.1", "1.0"))
        assertFalse(ReleaseVersion.isNewer("", "0.14.0"))
        assertFalse(ReleaseVersion.isNewer(null, "0.14.0"))
    }

    @Test fun aReleaseWithoutAssetsOffersNothing() {
        val withApk = """{"name":"0.15.0 (Build 45, 2026-12-04 22:00 CET)","assets":[{"name":"AudioKeyboard-0.15.0.apk"}]}"""
        assertEquals("0.15.0", ReleaseVersion.offered(withApk))
        assertNull(ReleaseVersion.offered("""{"name":"0.15.0 (Build 45)","assets":[]}"""))
        assertNull(ReleaseVersion.offered("""{"name":"0.15.0 (Build 45)"}"""))
        assertNull(ReleaseVersion.offered("""{"name":"Nightly","assets":[{"name":"x.apk"}]}"""))
    }
}
