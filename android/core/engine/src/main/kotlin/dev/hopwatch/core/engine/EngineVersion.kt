// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.engine

/** Parsed `engine/x.y.z+api.N` string returned by [EngineBinding.version]. */
public data class EngineVersion(
    public val major: Int,
    public val minor: Int,
    public val patch: Int,
    public val apiLevel: Int,
) {
    /** True when the app speaks the same API level as the engine (docs/ENGINE_API.md, "Versionamento"). */
    public val isCompatible: Boolean get() = apiLevel == SUPPORTED_API_LEVEL

    override fun toString(): String = "engine/$major.$minor.$patch+api.$apiLevel"

    public companion object {
        /** API level implemented by this app. Bump together with docs/ENGINE_API.md. */
        public const val SUPPORTED_API_LEVEL: Int = 1

        private val PATTERN = Regex("""^engine/(\d{1,9})\.(\d{1,9})\.(\d{1,9})\+api\.(\d{1,9})$""")

        /** Returns null if [raw] does not match `engine/x.y.z+api.N`. */
        public fun parse(raw: String): EngineVersion? {
            val groups = PATTERN.matchEntire(raw)?.groupValues ?: return null
            return EngineVersion(
                major = groups[1].toInt(),
                minor = groups[2].toInt(),
                patch = groups[3].toInt(),
                apiLevel = groups[4].toInt(),
            )
        }
    }
}
