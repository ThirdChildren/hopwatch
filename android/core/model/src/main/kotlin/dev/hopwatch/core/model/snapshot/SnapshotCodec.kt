// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.model.snapshot

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.TreeMap

/** Why an import was refused (the UI shows a message for each). */
enum class SnapshotError {
    /** More than [SnapshotCodec.MAX_BYTES], more than [SnapshotCodec.MAX_TOKENS] tokens, or out of memory. */
    TOO_LARGE,

    /** Not valid UTF-8 JSON. */
    NOT_JSON,

    /** JSON without a `format` starting with `hopwatch-snapshot-v`, or nested deeper than any snapshot. */
    NOT_A_SNAPSHOT,

    /** `hopwatch-snapshot-v2` or later: written by a newer HopWatch. */
    NEWER_VERSION,

    /** A v1 snapshot with missing fields, wrong types, values out of range or duplicate apps. */
    INVALID,
}

sealed interface SnapshotDecodeResult {
    data class Ok(
        val snapshot: SnapshotV1,
    ) : SnapshotDecodeResult

    data class Failed(
        val error: SnapshotError,
    ) : SnapshotDecodeResult
}

/**
 * JSON of `hopwatch-snapshot-v1` (card 11, ADR-046).
 * - [encode] is canonical: maps by key, lists of apps by key, versions
 *   sorted, so the same snapshot always gives the same bytes (export →
 *   import → export is identical). Indented, so the user can read what the
 *   file contains.
 * - [decode] reads every v1 file: unknown fields are ignored (later
 *   additions), a newer major version is refused, values out of range are
 *   refused. An imported file is hostile until proven otherwise: before any
 *   parsing a scan of the bytes caps the size ([MAX_BYTES]), the nesting
 *   ([MAX_DEPTH]) and the number of tokens ([MAX_TOKENS]), and finds
 *   `format`; the parse goes straight to [SnapshotV1] (no JSON tree), and an
 *   [OutOfMemoryError] is a refusal, not a crash of the process (which runs
 *   the VPN). Text fields lose format and control characters (bidi
 *   overrides), names must be DNS names.
 */
object SnapshotCodec {
    const val MAX_BYTES: Int = 20 * 1024 * 1024

    /** Deeper than any snapshot (6 levels) with room for later fields. */
    const val MAX_DEPTH: Int = 32

    /**
     * Strings, numbers and punctuation outside strings. An indented snapshot
     * has about one token every 17 bytes (≈ 1.2 million at [MAX_BYTES]); a
     * 20 MB array of digits has ten million.
     */
    const val MAX_TOKENS: Long = 2_000_000

    /** Longest snapshot name accepted (in characters). */
    const val MAX_NAME_LENGTH: Int = 200

    /** Byte order mark some editors put at the start of a UTF-8 file. */
    private const val BOM = "\uFEFF"

    private const val MAX_STRING_LENGTH = 1024
    private const val MAX_SDK = 10_000
    private const val MAX_ASN = 4_294_967_295L
    private val VERSION = Regex("""^hopwatch-snapshot-v(\d{1,9})(?:\.\d{1,9})*$""")
    private val COUNTRY = Regex("^[A-Z]{2}$")
    private val ASN_KEY = Regex("^(0|[1-9][0-9]{0,9})$")

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            prettyPrint = true
        }

    fun encode(snapshot: SnapshotV1): String = json.encodeToString(SnapshotV1.serializer(), canonical(snapshot))

    fun decode(bytes: ByteArray): SnapshotDecodeResult {
        if (bytes.size > MAX_BYTES) return SnapshotDecodeResult.Failed(SnapshotError.TOO_LARGE)
        val text =
            try {
                Charsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                return SnapshotDecodeResult.Failed(SnapshotError.NOT_JSON)
            } catch (_: OutOfMemoryError) {
                return SnapshotDecodeResult.Failed(SnapshotError.TOO_LARGE)
            }
        return decode(text)
    }

    fun decode(input: String): SnapshotDecodeResult =
        try {
            decodeChecked(input)
        } catch (_: OutOfMemoryError) {
            // The allocation that failed is released with the stack: the process lives on.
            SnapshotDecodeResult.Failed(SnapshotError.TOO_LARGE)
        }

    private fun decodeChecked(input: String): SnapshotDecodeResult {
        // UTF-8 is at most 3 bytes per UTF-16 unit: a cheap upper bound before the exact count.
        if (input.length > MAX_BYTES || (input.length * 3L > MAX_BYTES && input.toByteArray().size > MAX_BYTES)) {
            return SnapshotDecodeResult.Failed(SnapshotError.TOO_LARGE)
        }
        val text = input.removePrefix(BOM)
        val scan = scan(text)
        scan.error?.let { return SnapshotDecodeResult.Failed(it) }
        val format = scan.format ?: return SnapshotDecodeResult.Failed(SnapshotError.NOT_A_SNAPSHOT)
        val major =
            VERSION
                .matchEntire(format)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
                ?: return SnapshotDecodeResult.Failed(SnapshotError.NOT_A_SNAPSHOT)
        when {
            major > SnapshotV1.MAJOR_VERSION -> return SnapshotDecodeResult.Failed(SnapshotError.NEWER_VERSION)
            major < SnapshotV1.MAJOR_VERSION -> return SnapshotDecodeResult.Failed(SnapshotError.NOT_A_SNAPSHOT)
        }
        val snapshot =
            try {
                json.decodeFromString(SnapshotV1.serializer(), text)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: StackOverflowError) {
                null
            } ?: return SnapshotDecodeResult.Failed(SnapshotError.INVALID)
        val clean = sanitize(snapshot)
        if (!isValid(clean)) return SnapshotDecodeResult.Failed(SnapshotError.INVALID)
        return SnapshotDecodeResult.Ok(canonical(clean))
    }

    private class Scan(
        val error: SnapshotError? = null,
        val format: String? = null,
    )

    /**
     * One pass over the text, outside strings: nesting, tokens, balance, and
     * the string value of the top-level `format` key (the last one, as the
     * parser keeps the last). Never builds anything.
     */
    private fun scan(text: String): Scan {
        var i = 0
        val n = text.length
        while (i < n && text[i].isJsonSpace()) i++
        if (i == n) return Scan(SnapshotError.NOT_JSON)
        when (text[i]) {
            '{' -> Unit
            '[' -> return Scan(SnapshotError.NOT_A_SNAPSHOT)
            else -> return Scan(SnapshotError.NOT_JSON)
        }
        var depth = 0
        var tokens = 0L
        var format: String? = null
        // At depth 1: the next string is a key; after the key "format" and ':' the value.
        var expectKey = false
        var formatKey = false
        var formatValue = false
        var inLiteral = false
        while (i < n) {
            val c = text[i]
            if (c == '"') {
                val start = ++i
                var escaped = false
                while (i < n) {
                    val d = text[i]
                    if (escaped) {
                        escaped = false
                    } else if (d == '\\') {
                        escaped = true
                    } else if (d == '"') {
                        break
                    }
                    i++
                }
                if (i >= n) return Scan(SnapshotError.NOT_JSON)
                if (depth == 1) {
                    if (expectKey) {
                        formatKey = text.regionMatches(start, "format", 0, 6) && i - start == 6
                        expectKey = false
                    } else if (formatValue) {
                        format = text.substring(start, i).takeIf { it.length <= MAX_STRING_LENGTH }
                        formatValue = false
                    }
                }
                tokens++
                inLiteral = false
            } else if (c.isJsonSpace()) {
                inLiteral = false
            } else {
                when (c) {
                    '{', '[' -> {
                        depth++
                        if (depth > MAX_DEPTH) return Scan(SnapshotError.NOT_A_SNAPSHOT)
                        if (depth == 1) expectKey = c == '{'
                        if (depth == 2) formatValue = false
                        tokens++
                        inLiteral = false
                    }

                    '}', ']' -> {
                        depth--
                        if (depth < 0) return Scan(SnapshotError.NOT_JSON)
                        if (depth == 0 && text.substring(i + 1).isNotBlank()) return Scan(SnapshotError.NOT_JSON)
                        tokens++
                        inLiteral = false
                    }

                    ',' -> {
                        if (depth == 1) {
                            expectKey = true
                            formatValue = false
                        }
                        tokens++
                        inLiteral = false
                    }

                    ':' -> {
                        if (depth == 1) {
                            formatValue = formatKey
                            formatKey = false
                        }
                        tokens++
                        inLiteral = false
                    }

                    else -> {
                        // A number or a literal: one token however long.
                        if (!inLiteral) tokens++
                        inLiteral = true
                        if (depth == 1) formatValue = false
                    }
                }
            }
            if (tokens > MAX_TOKENS) return Scan(SnapshotError.TOO_LARGE)
            i++
        }
        if (depth != 0) return Scan(SnapshotError.NOT_JSON)
        return Scan(format = format)
    }

    private fun Char.isJsonSpace() = this == ' ' || this == '\n' || this == '\r' || this == '\t'

    /** Ranges of a v1 snapshot; a counter is never negative, an hourly series has 24 values, keys are unique. */
    fun isValid(s: SnapshotV1): Boolean {
        if (s.name.length > MAX_NAME_LENGTH) return false
        if (s.createdTs < 0 || s.period.from < 0 || s.period.to < s.period.from) return false
        with(s.coverage) {
            if (vpnActiveMs < 0 || periodMs < 0 || sessions < 0 || flows < 0 || flowsPublic < 0 || flowsNoGeo < 0) {
                return false
            }
        }
        if (s.os.sdk !in 1..MAX_SDK || s.userId < 0) return false
        val strings =
            listOfNotNull(
                s.os.name,
                s.os.release,
                s.os.build,
                s.os.securityPatch,
                s.producer.app,
                s.producer.engine,
                s.producer.geo?.country,
                s.producer.geo?.asn,
            )
        if (strings.any { it.length > MAX_STRING_LENGTH }) return false
        // One entry per app in each section: a duplicate would count an app twice in a comparison.
        if (s.apps
                .map { it.key }
                .toSet()
                .size != s.apps.size
        ) {
            return false
        }
        if (s.system
                .map { it.key }
                .toSet()
                .size != s.system.size
        ) {
            return false
        }
        return (s.apps + s.system).all(::isValid)
    }

    private fun isValid(app: SnapshotApp): Boolean {
        if (app.packageName == null && app.name == null) return false
        if (app.key.isEmpty()) return false
        if (listOfNotNull(app.packageName, app.name, app.label).any { it.length > MAX_STRING_LENGTH }) return false
        val counters =
            listOf(app.flows, app.up, app.down, app.flowsNoDomain, app.flowsFailed, app.flowsEch, app.flowsFrontOnly)
        if (counters.any { it < 0 }) return false
        if (app.versions.any { it.code < 0 || (it.name?.length ?: 0) > MAX_STRING_LENGTH }) return false
        if (!listOfNotNull(app.foreground, app.background).all(::isValid)) return false
        if (app.domains.any { (k, d) -> !isName(k) || !isValid(d) }) return false
        if (app.echFronts.any { (k, v) -> !isName(k) || !isValid(v) }) return false
        if (app.asns.any { (k, a) -> !ASN_KEY.matches(k) || k.toLong() > MAX_ASN || !isValid(a) }) return false
        if (app.countries.any { (k, v) -> !COUNTRY.matches(k) || !isValid(v) }) return false
        return isValid(app.hourly.screenOn) && isValid(app.hourly.screenOff)
    }

    /** A DNS name exactly as the aggregator writes it (lowercase ASCII, no trailing dot, no IP literal). */
    private fun isName(key: String) = PublicSuffixList.normalize(key) == key

    private fun isValid(v: SnapshotVolume) = v.flows >= 0 && v.up >= 0 && v.down >= 0

    private fun isValid(a: SnapshotAsn) =
        a.flows >= 0 && a.up >= 0 && a.down >= 0 && (a.org?.length ?: 0) <= MAX_STRING_LENGTH

    private fun isValid(d: SnapshotDomain) =
        d.flows >= 0 &&
            d.up >= 0 &&
            d.down >= 0 &&
            d.flowsFailed >= 0 &&
            (d.screenOff?.let(::isValid) ?: true) &&
            d.uncertainFlows >= 0 &&
            d.uncertainConfirmedFlows >= 0 &&
            d.dnsFlows >= 0 &&
            d.hostsOmitted >= 0 &&
            d.outerDns.all { (k, v) -> isName(k) && v >= 0 } &&
            d.hosts.all { (k, v) -> isName(k) && v >= 0 }

    private fun isValid(h: SnapshotHours) =
        listOf(h.flows, h.up, h.down).all { series -> series.size == SnapshotHours.HOURS && series.all { it >= 0 } }

    /**
     * Free text of an imported file without control and format characters
     * (Unicode Cc and Cf: C0, C1, bidi overrides, zero-width marks), so a name
     * cannot fake another or reorder what the screen shows.
     */
    fun cleanText(text: String): String =
        text.filterNot {
            val type = Character.getType(it).toByte()
            type == Character.CONTROL || type == Character.FORMAT
        }

    private fun sanitize(s: SnapshotV1): SnapshotV1 =
        s.copy(
            // A newer minor version is read as v1 and saved as v1.
            format = SnapshotV1.FORMAT,
            name = cleanText(s.name),
            os =
                s.os.copy(
                    name = cleanText(s.os.name),
                    release = cleanText(s.os.release),
                    build = s.os.build?.let(::cleanText),
                    securityPatch = s.os.securityPatch?.let(::cleanText),
                ),
            producer =
                s.producer.copy(
                    app = cleanText(s.producer.app),
                    engine = s.producer.engine?.let(::cleanText),
                    geo =
                        s.producer.geo?.let { g ->
                            g.copy(country = g.country?.let(::cleanText), asn = g.asn?.let(::cleanText))
                        },
                ),
            apps = s.apps.map(::sanitize),
            system = s.system.map(::sanitize),
        )

    private fun sanitize(app: SnapshotApp): SnapshotApp =
        app.copy(
            packageName = app.packageName?.let(::cleanText),
            name = app.name?.let(::cleanText),
            label = app.label?.let(::cleanText),
            versions = app.versions.map { v -> v.copy(name = v.name?.let(::cleanText)) },
            asns = app.asns.mapValues { (_, a) -> a.copy(org = a.org?.let(::cleanText)) },
        )

    /** Sorted maps and lists: the same content always encodes to the same text. */
    fun canonical(s: SnapshotV1): SnapshotV1 =
        s.copy(
            apps = s.apps.map(::canonical).sortedWith(APP_ORDER),
            system = s.system.map(::canonical).sortedWith(APP_ORDER),
        )

    private fun canonical(app: SnapshotApp): SnapshotApp =
        app.copy(
            versions = app.versions.distinct().sortedWith(compareBy({ it.code }, { it.name })),
            domains =
                TreeMap(
                    app.domains.mapValues { (_, d) ->
                        d.copy(hosts = TreeMap(d.hosts), outerDns = TreeMap(d.outerDns))
                    },
                ),
            echFronts = TreeMap(app.echFronts),
            asns = TreeMap<String, SnapshotAsn>(compareBy({ it.length }, { it })).apply { putAll(app.asns) },
            countries = TreeMap(app.countries),
        )

    private val APP_ORDER: Comparator<SnapshotApp> =
        compareBy<SnapshotApp>({ it.key }, { it.packageName == null }, { it.label })
}
