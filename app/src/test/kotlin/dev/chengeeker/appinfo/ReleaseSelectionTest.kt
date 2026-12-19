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
        assertEquals(Candidate("v4.0.0", "3.9.1", false, apk = pair.apks.single()), mixed.select(listOf(pair), false, "3.9.1", 1))
    }

    @Test fun displayBuildAndDownloadOnlyOneMatchingPackage() {
        val app = ReleaseFeed("Review")
        val apk = "Review_v3.20.1.apk"
        val release = Release("v3.20.1", false, apks = listOf("ReviewX_v3.20.1.apk", apk,
            "Review_v3.20.1_x86.apk", "Review_v3.20.1-debug.apk", "Review_v3.20.0.apk"),
            notes = "Review 3.20.1+318\nPreviously 3.20.0+317")
        val update = app.select(listOf(release), false, "3.19.0", 310)!!
        assertTrue(update.newer)
        assertEquals("3.20.1（318）", update.label)
        assertEquals(apk, update.apk)
        assertFalse(app.select(listOf(release), false, "3.20.2", 319)!!.newer)
        assertFalse(app.select(listOf(release), false, "3.20.0", 320)!!.newer)
        assertTrue(app.select(listOf(release), false, "3.20.1", 317)!!.newer)
        val files = listOf("Review-3.20.1-arm64.apk", "Review_v3.20.1_arm64-v8a.apk", apk)
        assertNull(app.select(listOf(release.copy(apks = files)), false, "3.18.0", 300)!!.apk)
        val wrong = listOf("../$apk", "Review_v3.20.1-unsigned.apk", "https://other.test/$apk")
        assertNull(app.select(listOf(release.copy(apks = wrong)), false, "3.18.0", 300)!!.apk)
    }

    @Test fun tagSourceHasToDescribeTheExactRelease() {
        val script = """defaultConfig { versionCode = 42; versionName = "2.3.1"; minSdk = 26 }"""
        assertEquals(42L, taggedBuild(script, "2.3.1"))
        assertNull(taggedBuild(script, "2.3.0"))
        assertNull(taggedBuild(script + "\nversionCode = 43", "2.3.1"))
        assertNull(taggedBuild(script.replace("42", "42 + 1"), "2.3.1"))
        assertEquals(51L, taggedBuild("versionCode = 51\nversionName = \"3.0.0\"", "3.0.0"))
    }

    @Test fun platformNamesCodesAndSidePackagesStaySeparate() {
        fun from(repo: ReleaseFeed, tag: String, apk: String, notes: String = "") =
            repo.select(listOf(Release(tag, false, apks = listOf(apk), notes = notes)), false, "0.1.0", 1)
        val hinge = ReleaseFeed("Hinge", androidAssets = true)
        assertNull(from(hinge, "v3.4.0", "Hinge-Standby-3.4.0-arm64.apk"))
        assertEquals("3.4.0", from(hinge, "v3.5.0", "Hinge-3.4.0-Android-arm64.apk")?.version)
        assertEquals(219L, hinge.select(listOf(Release("v3.1.0-pre8", true,
            apks = listOf("Hinge-3.1.0-pre8-Android-arm64.apk"), notes = "Android 3.1.0（219）")),
            true, "3.0.0", 195)?.code)
        assertEquals(104L, from(ReleaseFeed("Ycoo-Community"), "v2.1.1", "Ycoo-Community_2.1.1_104_arm64.apk")?.code)
        assertEquals("3.2.5（131）", from(ReleaseFeed("Lurk", numberedBuilds = true),
            "v3.2.5+131", "Lurk-Compose-v3.2.5+131-arm64-v8a.apk")?.label)
        assertEquals(2L, from(ReleaseFeed("Qili", prefix = "android-"), "android-v1.1.0",
            "Qili_v1.1.0_arm64-v8a.apk", "1.1.0 (2)")?.code)
        assertNull(from(ReleaseFeed("MathPlanet"), "v2.4.1", "MathPlanet-v2.4.1-developer-signed.apk")?.apk)
        assertNotNull(from(ReleaseFeed("MathPlanet"), "v2.4.1", "MathPlanet-v2.4.1-signed.apk")?.apk)
    }
}
