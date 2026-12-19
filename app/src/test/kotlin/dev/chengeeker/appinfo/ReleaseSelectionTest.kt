package dev.chengeeker.appinfo

import org.junit.Assert.*
import org.junit.Test

class ReleaseSelectionTest {
    private val feed = ReleaseFeed("Example")

    @Test fun highestVersionWinsEvenIfTheServerListsAnOlderTagFirst() {
        val result = feed.select(listOf(Release("v1.9.9", false), Release("v1.10.0", false),
            Release("v2.0.0", false, draft = true), Release("not-a-version", false),
            Release("v1.11.0-rc.1", true)), false, "1.9.9", 7)
        assertEquals(Candidate("v1.10.0", "1.10.0", true), result)
    }

    @Test fun channelsAreIndependentAndPreviewNumbersAreNumeric() {
        val list = listOf(Release("v1.2.0-rc.2", true), Release("v1.2.0-rc.10", true), Release("v1.2.0", false))
        assertEquals("1.2.0-rc.10", feed.select(list, true, "1.2.0-rc.2", 1)?.version)
        assertTrue(feed.select(list, false, "1.2.0-rc.10", 1)!!.newer)
        assertFalse(feed.select(list, true, "1.2.0", 1)!!.newer)
        assertNull(feed.select(list.take(2), false, "1.2.0", 1))
        assertNull(feed.select(emptyList(), true, "1.2.0", 1))
    }

    @Test fun equalOrOlderIsNeverOfferedAndOnlyOptedInBuildCodesCount() {
        val list = listOf(Release("v3.2.1+127", false), Release("v3.2.5+131", false))
        val numbered = feed.copy(numberedBuilds = true)
        assertFalse(numbered.select(list, false, "3.2.5", 131)!!.newer)
        assertTrue(numbered.select(list, false, "3.2.5", 130)!!.newer)
        assertFalse(feed.select(list, false, "3.2.5", 130)!!.newer)
        assertFalse(feed.select(list, false, "3.3.0", 1)!!.newer)
    }

    @Test fun platformFilterExcludesUnrelatedTagsAndDesktopOnlyBuilds() {
        val android = feed.copy(prefix = "android-")
        val releases = listOf(Release("v8.0.0", false), Release("android-v1.2.0", false))
        assertEquals("1.2.0", android.select(releases, false, "1.0.0", 2)?.version)
        val mixed = feed.copy(androidAssets = true)
        assertNull(mixed.select(releases, false, "1.0.0", 1))
        val pair = Release("v4.0.0", false, apks = listOf("Example-3.9.1-Android-arm64.apk"))
        assertEquals(Candidate("v4.0.0", "3.9.1", false), mixed.select(listOf(pair), false, "3.9.1", 1))
    }
}
