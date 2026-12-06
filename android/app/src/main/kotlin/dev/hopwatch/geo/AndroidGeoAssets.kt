// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.geo

import android.content.res.AssetManager
import java.io.IOException
import java.io.InputStream

/** [GeoAssets] on the APK's `assets/geo/`, filled by `make geodata` (ADR-048). */
class AndroidGeoAssets(
    private val assets: AssetManager,
) : GeoAssets {
    override fun names(): Set<String> =
        try {
            assets.list(DIR)?.toSet().orEmpty()
        } catch (_: IOException) {
            emptySet()
        }

    override fun open(name: String): InputStream = assets.open("$DIR/$name", AssetManager.ACCESS_STREAMING)

    private companion object {
        const val DIR = "geo"
    }
}
