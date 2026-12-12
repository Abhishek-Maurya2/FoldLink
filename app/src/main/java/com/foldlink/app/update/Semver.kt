package com.foldlink.app.update

/**
 * Semantic version representation supporting optional `v` prefix, pre-release labels,
 * and build metadata (ignored during precedence comparison per SemVer 2.0.0).
 */
data class Semver(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: String? = null
) : Comparable<Semver> {

    override fun compareTo(other: Semver): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)

        val aPre = preRelease
        val bPre = other.preRelease
        if (aPre == null && bPre == null) return 0
        if (aPre == null) return 1 // Normal release > pre-release
        if (bPre == null) return -1

        val aParts = aPre.split('.')
        val bParts = bPre.split('.')
        val minLen = minOf(aParts.size, bParts.size)
        for (i in 0 until minLen) {
            val ap = aParts[i]
            val bp = bParts[i]
            val aNum = ap.toIntOrNull()
            val bNum = bp.toIntOrNull()
            val cmp = when {
                aNum != null && bNum != null -> aNum.compareTo(bNum)
                aNum != null && bNum == null -> -1 // Numeric identifiers have lower precedence
                aNum == null && bNum != null -> 1
                else -> ap.compareTo(bp)
            }
            if (cmp != 0) return cmp
        }
        return aParts.size.compareTo(bParts.size)
    }

    override fun toString(): String = buildString {
        append("$major.$minor.$patch")
        if (!preRelease.isNullOrBlank()) {
            append("-$preRelease")
        }
    }

    companion object {
        fun parse(raw: String): Semver? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val withoutPrefix = if (trimmed.startsWith('v', ignoreCase = true)) {
                trimmed.substring(1).trim()
            } else {
                trimmed
            }
            if (withoutPrefix.isEmpty()) return null

            val withoutBuild = withoutPrefix.substringBefore('+')
            val dashIndex = withoutBuild.indexOf('-')
            val corePart = if (dashIndex >= 0) withoutBuild.substring(0, dashIndex) else withoutBuild
            val preReleasePart = if (dashIndex >= 0) {
                withoutBuild.substring(dashIndex + 1).takeIf { it.isNotBlank() }
            } else {
                null
            }

            val segments = corePart.split('.')
            if (segments.isEmpty() || segments.size > 3) return null
            val nums = segments.map { it.toIntOrNull() ?: return null }
            if (nums.any { it < 0 }) return null

            return Semver(
                major = nums[0],
                minor = nums.getOrElse(1) { 0 },
                patch = nums.getOrElse(2) { 0 },
                preRelease = preReleasePart
            )
        }

        fun isNewerVersion(latestTag: String, currentVersion: String): Boolean {
            val latest = parse(latestTag) ?: return false
            val current = parse(currentVersion) ?: return false
            return latest > current
        }
    }
}
