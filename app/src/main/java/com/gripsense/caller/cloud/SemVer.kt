package com.gripsense.caller.cloud

/**
 * 极简语义化版本号（仅用于从 GitHub Release Tag / versionName 里取主版本信息）。
 * "v2.19.0"、"2.19.0-gripsense-v27" 都会解析为 2.19.0；"build-96" 这类无版本号 tag 返回 null。
 */
data class SemVer(val major: Int, val minor: Int, val patch: Int) : Comparable<SemVer> {

    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val PATTERN = Regex("""^[vV]?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:[-+].*)?$""")

        fun parse(text: String?): SemVer? {
            val raw = text?.trim().orEmpty()
            if (raw.isEmpty()) return null
            val match = PATTERN.matchEntire(raw) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].let { if (it.isEmpty()) 0 else (it.toIntOrNull() ?: return null) }
            val patch = match.groupValues[3].let { if (it.isEmpty()) 0 else (it.toIntOrNull() ?: return null) }
            return SemVer(major, minor, patch)
        }
    }
}
