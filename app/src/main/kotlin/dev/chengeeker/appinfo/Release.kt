package dev.chengeeker.appinfo

internal data class Release(
    val tag: String,
    val preview: Boolean,
    val draft: Boolean = false,
    val apks: List<String> = emptyList(),
    val notes: String = ""
)

internal data class ReleaseFeed(
    val repository: String,
    val prefix: String = "",
    val androidAssets: Boolean = false,
    val numberedBuilds: Boolean = false
)

internal data class Candidate(
    val tag: String,
    val version: String,
    val newer: Boolean,
    val code: Long? = null,
    val apk: String? = null
) {
    val label: String get() = "$version（${code ?: "构建号未提供"}）"

    fun withBuild(build: Long?, installed: String, currentCode: Long): Candidate {
        if (build == null) return this
        val same = parseVersion(version) == parseVersion(installed)
        return copy(code = build, newer = build > currentCode && (newer || same))
    }
}

private val versionPattern = Regex(
    """[vV]?(\d+(?:\.\d+){1,3})(?:-([0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*))?(?:\+([0-9A-Za-z.-]+))?"""
)
private val parts = Regex("""[0-9]+|[A-Za-z]+""")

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

private fun parseVersion(name: String): Version? {
    val match = versionPattern.matchEntire(name.trim()) ?: return null
    val numbers = match.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
    val suffix = parts.findAll(match.groupValues[2].lowercase()).map { it.value }.toList()
    return Version(numbers, suffix, 0)
}

private fun String.buildCode() = toLongOrNull()?.takeIf { it in 1L..2_100_000_000L }

private fun Release.noteCode(name: String): Long? {
    val escaped = Regex.escape(name)
    val recorded = Regex("""(?<![\d.])$escaped(?:\+|\s*[（(])(\d+)(?!\w)""")
    return recorded.findAll(notes).mapNotNull { it.groupValues[1].buildCode() }.distinct().toList().singleOrNull()
}

internal fun taggedBuild(script: String, expected: String): Long? {
    val name = Regex("""(?m)(?:^|[;{])\s*versionName\s*=\s*"([^"]+)"[ \t]*(?=[;}]|//|$)""")
        .findAll(script).singleOrNull()?.groupValues?.get(1)
    if (name != expected) return null
    return Regex("""(?m)(?:^|[;{])\s*versionCode\s*=\s*(\d+)[ \t]*(?=[;}]|//|$)""")
        .findAll(script).singleOrNull()?.groupValues?.get(1)?.buildCode()
}

private data class PackageFile(val name: String, val code: Long?, val arm64: Boolean)

private fun ReleaseFeed.packageFile(files: List<String>, name: String, tagCode: Long?): PackageFile? {
    val aliases = when (repository) {
        "Lurk" -> listOf("Lurk-Compose", "Lurk")
        "Hinge-Xposed" -> listOf("Hinge-Standby", "Hinge-Xposed")
        "MT-Forum" -> listOf("MT-Forum", "MT论坛")
        "Lucent-Player" -> listOf("LucentPlayer", "Lucent-Player")
        "Ycoo-Community" -> listOf("Ycoo-Community", "源社区")
        else -> listOf(repository)
    }.joinToString("|") { Regex.escape(it) }
    val file = Regex(
        """(?i)(?:$aliases)[_-]v?${Regex.escape(name)}(?:[+_](\d+))?(?:[-_]android)?""" +
            """(?:[-_](arm64(?:-v8a)?|universal))?(?:-orbit)?(?:-signed)?\.apk"""
    )
    val matches = files.mapNotNull { path ->
        val match = file.matchEntire(path) ?: return@mapNotNull null
        val digits = match.groupValues[1]
        val code = if (digits.isEmpty()) null else digits.buildCode() ?: return@mapNotNull null
        if (tagCode != null && code != null && tagCode != code) return@mapNotNull null
        PackageFile(path, code, match.groupValues[2].startsWith("arm64", ignoreCase = true))
    }
    return matches.filter { it.arm64 }.ifEmpty { matches }.singleOrNull()
}

internal fun ReleaseFeed.select(
    releases: List<Release>,
    preview: Boolean,
    installed: String,
    versionCode: Long
): Candidate? {
    val current = parseVersion(installed) ?: return null
    val platform = Regex("""(?i)${Regex.escape(repository)}-(.+)-Android-arm64(?:-v8a)?\.apk""")
    return releases.asSequence().filter { !it.draft && it.preview == preview && it.tag.startsWith(prefix) }
        .mapNotNull { release ->
            val tag = release.tag.removePrefix(prefix)
            if (parseVersion(tag) == null || tag != tag.trim()) return@mapNotNull null
            val android = if (androidAssets) release.apks.mapNotNull {
                platform.matchEntire(it)?.groupValues?.get(1)
            }.distinct() else emptyList()
            if (android.size > 1) return@mapNotNull null
            val raw = (android.singleOrNull() ?: tag).removePrefix("v").removePrefix("V")
            val version = parseVersion(raw) ?: return@mapNotNull null
            val name = raw.substringBefore('+')
            val tagCode = if (numberedBuilds) raw.substringAfter('+', "").buildCode() else null
            val asset = packageFile(release.apks, name, tagCode)
            if (androidAssets && android.isEmpty() && asset == null) return@mapNotNull null
            val baseName = name.substringBefore('-')
            val androidCode = if (androidAssets && release.preview && name != baseName) {
                Regex("""(?i)Android\s+${Regex.escape(baseName)}\s*[（(](\d+)[）)]""")
                    .find(release.notes)?.groupValues?.get(1)?.buildCode()
            } else null
            val code = tagCode ?: asset?.code ?: release.noteCode(name) ?: androidCode
            val candidate = Candidate(release.tag, name, version > current, apk = asset?.name)
                .withBuild(code, installed, versionCode)
            version.copy(build = code ?: 0) to candidate
        }.maxByOrNull { it.first }?.second
}
