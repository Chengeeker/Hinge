package dev.chengeeker.appinfo

internal data class Release(
    val tag: String,
    val preview: Boolean,
    val draft: Boolean = false,
    val apks: List<String> = emptyList()
)

internal data class ReleaseFeed(
    val repository: String,
    val prefix: String = "",
    val androidAssets: Boolean = false,
    val numberedBuilds: Boolean = false
)

internal data class Candidate(val tag: String, val version: String, val newer: Boolean)

private val versionPattern = Regex(
    """[vV]?(\d+(?:\.\d+){1,3})(?:-([0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*))?(?:\+([0-9A-Za-z.-]+))?"""
)
private val parts = Regex("""[0-9]+|[A-Za-z]+""")
private val androidApk = Regex("""(?i)^[a-z0-9_]+-(.+)-Android-arm64(?:-v8a)?\.apk$""")

private data class Version(val numbers: List<Int>, val suffix: List<String>, val build: Long) : Comparable<Version> {
    override fun compareTo(other: Version): Int {
        for (i in 0..3) {
            val result = (numbers.getOrNull(i) ?: 0).compareTo(other.numbers.getOrNull(i) ?: 0)
            if (result != 0) return result
        }
        if (suffix.isEmpty() != other.suffix.isEmpty()) return if (suffix.isEmpty()) 1 else -1
        for (i in 0 until minOf(suffix.size, other.suffix.size)) {
            val a = suffix[i]
            val b = other.suffix[i]
            val result = when {
                a.first().isDigit() && b.first().isDigit() -> a.length.compareTo(b.length).takeIf { it != 0 } ?: a.compareTo(b)
                a.first().isDigit() -> -1
                b.first().isDigit() -> 1
                else -> a.compareTo(b)
            }
            if (result != 0) return result
        }
        return suffix.size.compareTo(other.suffix.size).takeIf { it != 0 } ?: build.compareTo(other.build)
    }
}

private fun parseVersion(name: String, buildNumber: Long = 0): Version? {
    val match = versionPattern.matchEntire(name.trim()) ?: return null
    val numbers = match.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
    val suffix = parts.findAll(match.groupValues[2].lowercase()).map { it.value }.toList()
    return Version(numbers, suffix, match.groupValues[3].toLongOrNull() ?: buildNumber)
}

internal fun ReleaseFeed.select(
    releases: List<Release>,
    preview: Boolean,
    installed: String,
    versionCode: Long
): Candidate? {
    val current = parseVersion(installed, if (numberedBuilds) versionCode else 0) ?: return null
    return releases.asSequence().filter { !it.draft && it.preview == preview && it.tag.startsWith(prefix) }
        .mapNotNull { release ->
            if (androidAssets && release.apks.isEmpty()) return@mapNotNull null
            val tagName = release.tag.removePrefix(prefix)
            if (parseVersion(tagName) == null) return@mapNotNull null
            val deviceName = if (androidAssets) release.apks.firstNotNullOfOrNull {
                androidApk.matchEntire(it)?.groupValues?.get(1)
            } else null
            val name = (deviceName ?: tagName).removePrefix("v").removePrefix("V")
            val version = parseVersion(name) ?: return@mapNotNull null
            val comparable = if (numberedBuilds) version else version.copy(build = 0)
            comparable to Candidate(release.tag, name, comparable > current)
        }.maxByOrNull { it.first }?.second
}
