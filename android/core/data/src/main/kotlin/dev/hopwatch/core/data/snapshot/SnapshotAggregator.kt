// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.snapshot

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import dev.hopwatch.core.data.db.HopDatabase
import dev.hopwatch.core.data.db.dao.UidNameDetailRow
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.repo.IpClass
import dev.hopwatch.core.model.DomainSource
import dev.hopwatch.core.model.Uids
import dev.hopwatch.core.model.snapshot.PublicSuffixList
import dev.hopwatch.core.model.snapshot.SnapshotApp
import dev.hopwatch.core.model.snapshot.SnapshotAsn
import dev.hopwatch.core.model.snapshot.SnapshotCoverage
import dev.hopwatch.core.model.snapshot.SnapshotDomain
import dev.hopwatch.core.model.snapshot.SnapshotHourly
import dev.hopwatch.core.model.snapshot.SnapshotHours
import dev.hopwatch.core.model.snapshot.SnapshotOs
import dev.hopwatch.core.model.snapshot.SnapshotPeriod
import dev.hopwatch.core.model.snapshot.SnapshotProducer
import dev.hopwatch.core.model.snapshot.SnapshotV1
import dev.hopwatch.core.model.snapshot.SnapshotVersion
import dev.hopwatch.core.model.snapshot.SnapshotVolume
import java.time.Instant
import java.time.ZoneId

/** What the snapshot says about who made it (card 11). */
data class SnapshotMeta(
    val name: String,
    val createdTs: Long,
    val os: SnapshotOs,
    val producer: SnapshotProducer,
    val userId: Int,
)

/** Result of [SnapshotAggregator.completeGeo]. */
data class GeoCompletion(
    /** No GeoIP database loaded (or no engine): nothing looked up, the flows stay without geo. */
    val skipped: Boolean,
    val lookedUp: Int = 0,
    val flowsUpdated: Long = 0,
)

/**
 * Builds a `hopwatch-snapshot-v1` from the flows of a period (card 11,
 * docs/plans/M1.md §4.7) with SQL group queries: per UID the totals, the
 * names grouped by eTLD+1 ([PublicSuffixList]), ASNs, countries, ECH fronts,
 * versions and the volumes by local hour and screen state.
 *
 * - UIDs below 10000 in the profile and UID -1 go to `system`, the others
 *   to `apps` (with the package when the UID has a single one).
 * - Before aggregating, flows without country or ASN are completed with the
 *   engine's `LookupGeo` ([completeGeo], finding 22); with no GeoIP database
 *   loaded nothing is looked up and the snapshot declares how many public
 *   flows have no geo ([SnapshotCoverage.flowsNoGeo]).
 * - Addresses never reach the snapshot: names that are IP literals count as
 *   flows without a name, destinations only feed the counters.
 * - The hour is the local hour of [zone] at the creation, applied to the
 *   flow start (a long flow counts in the hour it started).
 */
class SnapshotAggregator(
    private val db: HopDatabase,
    private val geo: GeoLookup?,
    /** Wraps every write (the ingestor's lock: one writer, ADR-044). */
    private val exclusive: suspend (suspend () -> Unit) -> Unit = { it() },
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val publicSuffixes: () -> PublicSuffixList = PublicSuffixList::bundled,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao = db.snapshotDao()

    /**
     * Fills `cc`, `asn` and `asOrg` of the flows of [from, to) that miss one
     * of them, by blocks of at most [GeoLookup.MAX_BATCH] public addresses.
     * Idempotent: a value already there is never changed, an address the
     * databases do not know stays as it is.
     */
    suspend fun completeGeo(
        from: Long,
        to: Long,
    ): GeoCompletion {
        val lookup = geo ?: return GeoCompletion(skipped = true)
        val loaded = lookup.loaded()
        if (loaded == null || (!loaded.country && !loaded.asn)) return GeoCompletion(skipped = true)
        var after = ""
        var lookedUp = 0
        var updated = 0L
        while (true) {
            val block = dao.destinationsWithoutGeo(from, to, after, GeoLookup.MAX_BATCH)
            if (block.isEmpty()) break
            after = block.last()
            // Private and special addresses have no geo: never sent.
            val public = block.filter(IpClass::isPublic)
            if (public.isNotEmpty()) {
                val asked = public.toHashSet()
                lookedUp += public.size
                val answers =
                    lookup
                        .lookup(public)
                        .filter { it.ip in asked && (it.cc != null || it.asn != null) }
                        .distinctBy { it.ip }
                if (answers.isNotEmpty()) {
                    exclusive {
                        db.withWriteTransaction {
                            for (a in answers) updated += dao.completeGeo(a.ip, from, to, a.cc, a.asn, a.org)
                        }
                    }
                }
            }
            if (block.size < GeoLookup.MAX_BATCH) break
        }
        return GeoCompletion(skipped = false, lookedUp = lookedUp, flowsUpdated = updated)
    }

    /**
     * The snapshot of the flows started in [from, to), after [completeGeo].
     * Every read runs in one read transaction: the ingestor may write
     * meanwhile, but the totals, names and hours all see the same flows.
     */
    suspend fun aggregate(
        from: Long,
        to: Long,
        meta: SnapshotMeta,
    ): SnapshotV1 {
        require(to >= from) { "bad period" }
        completeGeo(from, to)
        val psl = publicSuffixes()
        val zone = zone()
        return db.withReadTransaction { read(from, to, meta, psl, zone) }
    }

    private suspend fun read(
        from: Long,
        to: Long,
        meta: SnapshotMeta,
        psl: PublicSuffixList,
        zone: ZoneId,
    ): SnapshotV1 {
        val apps = db.appDao().all().associateBy { it.uid }
        // One builder per final key and section: UIDs with the same key are merged.
        val byKey = LinkedHashMap<Pair<Boolean, String>, AppBuilder>()
        val byUid = HashMap<Int, AppBuilder>()
        var totalFlows = 0L
        for (row in dao.totalsByUid(from, to)) {
            totalFlows += row.flows
            val identity = identity(row.uid, apps[row.uid])
            val b = byKey.getOrPut(identity.system to identity.key) { AppBuilder(identity) }
            b.noteApp(apps[row.uid])
            byUid[row.uid] = b
            b.flows += row.flows
            b.up += row.up
            b.down += row.down
            b.failed += row.failed
            b.ech += row.ech
            b.foreground.add(row.fgFlows, row.fgUp, row.fgDown)
            b.background.add(row.bgFlows, row.bgUp, row.bgDown)
        }
        for (row in dao.namesByUid(from, to)) {
            val b = byUid[row.uid] ?: continue
            val host = row.name?.let(PublicSuffixList::normalize)
            val key = host?.takeIf { IpClass.isPublic(row.dstIp) }?.let { shareableKey(it, psl) }
            if (host == null || key == null) {
                b.unnamed += row.flows
                if (row.front) b.frontOnly += row.flows
                continue
            }
            var confirmed = false
            var outer: String? = null
            if (row.src == DomainSource.SNI_OUTER.wire) {
                val dnsKey = row.dnsName?.let(PublicSuffixList::normalize)?.let { shareableKey(it, psl) }
                if (dnsKey == key) confirmed = true else outer = dnsKey
            }
            b.domain(key).add(row, host, shareable = !hasIpv4(host), confirmed = confirmed, outer = outer)
        }
        for (row in dao.echFrontsByUid(from, to)) {
            val name = PublicSuffixList.normalize(row.name) ?: continue
            if (shareableKey(name, psl) == null || hasIpv4(name)) continue
            byUid[row.uid]?.echFronts?.add(name, row.flows, row.up, row.down)
        }
        for (row in dao.asnsByUid(from, to)) {
            val b = byUid[row.uid] ?: continue
            val key = row.asn.toString()
            val old = b.asns[key]
            b.asns[key] =
                SnapshotAsn(
                    org = old?.org ?: row.org,
                    flows = (old?.flows ?: 0) + row.flows,
                    up = (old?.up ?: 0) + row.up,
                    down = (old?.down ?: 0) + row.down,
                )
        }
        for (row in dao.countriesByUid(from, to)) {
            val cc = row.name.uppercase()
            if (!COUNTRY.matches(cc)) continue
            byUid[row.uid]?.countries?.add(cc, row.flows, row.up, row.down)
        }
        for (row in dao.bucketsByUid(from, to, BUCKET_MS)) {
            val b = byUid[row.uid] ?: continue
            val hour = Instant.ofEpochMilli(row.bucket * BUCKET_MS).atZone(zone).hour
            val hours = if (row.screenOn) b.screenOn else b.screenOff
            hours.flows[hour] += row.flows
            hours.up[hour] += row.up
            hours.down[hour] += row.down
        }
        for (row in dao.versionsByUid(from, to)) {
            byUid[row.uid]?.versions?.add(SnapshotVersion(row.code, row.name))
        }

        var publicFlows = 0L
        var noGeo = 0L
        for (row in dao.geoByDestination(from, to)) {
            if (!IpClass.isPublic(row.dstIp)) continue
            publicFlows += row.flows
            noGeo += row.noGeo
        }

        // The section follows the UID (identity), not the system flag of the app row.
        val (system, user) = byKey.values.partition { it.system }
        return SnapshotV1(
            name = meta.name,
            createdTs = meta.createdTs,
            period = SnapshotPeriod(from, to),
            coverage = coverage(from, to, totalFlows, publicFlows, noGeo),
            os = meta.os,
            producer = meta.producer,
            userId = meta.userId,
            apps = user.map { it.build() },
            system = system.map { it.build() },
        )
    }

    /** VPN time inside [from, to) from the sessions; an open session counts until now. */
    suspend fun coverage(
        from: Long,
        to: Long,
        flows: Long = 0,
        flowsPublic: Long = 0,
        flowsNoGeo: Long = 0,
    ): SnapshotCoverage {
        val now = clock()
        val sessions = dao.sessionsOverlapping(from, to)
        var active = 0L
        for (s in sessions) {
            val end = minOf(s.endTs ?: now, to)
            val start = maxOf(s.startTs, from)
            if (end > start) active += end - start
        }
        return SnapshotCoverage(
            vpnActiveMs = active,
            periodMs = to - from,
            sessions = sessions.size,
            flows = flows,
            flowsPublic = flowsPublic,
            flowsNoGeo = flowsNoGeo,
        )
    }

    /**
     * The eTLD+1 of [host] when the name can leave the phone: a TLD of the
     * ICANN section other than `arpa`, and no IPv4 written in the key
     * (`1-2-3-4.nip.io`). Null for local and private names.
     */
    private fun shareableKey(
        host: String,
        psl: PublicSuffixList,
    ): String? {
        if (!psl.isIcannName(host)) return null
        return psl.groupKey(host)?.takeIf { !hasIpv4(it) }
    }

    /** Who a UID is in the snapshot: the same key on every device and profile. */
    private data class Identity(
        val system: Boolean,
        val packageName: String?,
        val name: String?,
    ) {
        val key: String get() = packageName ?: name.orEmpty()
    }

    private fun identity(
        uid: Int,
        app: AppEntity?,
    ): Identity {
        if (uid < 0) return Identity(system = true, packageName = null, name = SnapshotV1.UNKNOWN_NAME)
        val fallback = "uid:${uid % Uids.PER_USER_RANGE}"
        if (Uids.isSystem(uid)) return Identity(true, null, stableName(uid, app?.name) ?: fallback)
        val pkg = app?.packageName
        return Identity(false, pkg, if (pkg == null) stableName(uid, app?.name) ?: fallback else null)
    }

    private class Volume {
        var flows = 0L
        var up = 0L
        var down = 0L

        fun add(
            flows: Long,
            up: Long,
            down: Long,
        ) {
            this.flows += flows
            this.up += up
            this.down += down
        }

        fun build(): SnapshotVolume? = if (flows == 0L) null else SnapshotVolume(flows, up, down)
    }

    private class Volumes {
        private val map = HashMap<String, Volume>()

        fun add(
            key: String,
            flows: Long,
            up: Long,
            down: Long,
        ) = map.getOrPut(key) { Volume() }.add(flows, up, down)

        fun build(): Map<String, SnapshotVolume> = map.mapNotNull { (k, v) -> v.build()?.let { k to it } }.toMap()
    }

    private class AppBuilder(
        private val identity: Identity,
    ) {
        var flows = 0L
        var up = 0L
        var down = 0L
        var failed = 0L
        var ech = 0L
        var unnamed = 0L
        var frontOnly = 0L
        val foreground = Volume()
        val background = Volume()
        private val domains = HashMap<String, DomainBuilder>()
        val echFronts = Volumes()
        val asns = HashMap<String, SnapshotAsn>()
        val countries = Volumes()
        val versions = LinkedHashSet<SnapshotVersion>()
        val screenOn = HoursBuilder()
        val screenOff = HoursBuilder()

        /** Label and system flag of the most recently seen UID of the key. */
        private var latest: AppEntity? = null

        val system: Boolean get() = identity.system

        fun noteApp(app: AppEntity?) {
            if (app == null) return
            val l = latest
            if (l == null || app.firstSeen > l.firstSeen || (app.firstSeen == l.firstSeen && app.uid > l.uid)) {
                latest = app
            }
        }

        fun domain(key: String) = domains.getOrPut(key) { DomainBuilder() }

        fun build() =
            SnapshotApp(
                packageName = identity.packageName,
                name = identity.name,
                label = latest?.label,
                system = identity.system || latest?.isSystem == true,
                versions = versions.toList(),
                flows = flows,
                up = up,
                down = down,
                flowsNoDomain = unnamed,
                flowsFailed = failed,
                flowsEch = ech,
                flowsFrontOnly = frontOnly,
                foreground = foreground.build(),
                background = background.build(),
                domains = domains.mapValues { it.value.build() },
                echFronts = echFronts.build(),
                asns = asns,
                countries = countries.build(),
                hourly = SnapshotHourly(screenOn.build(), screenOff.build()),
            )
    }

    private class DomainBuilder {
        private var flows = 0L
        private var up = 0L
        private var down = 0L
        private var failed = 0L
        private val screenOff = Volume()
        private var uncertain = 0L
        private var confirmed = 0L
        private val outerDns = HashMap<String, Long>()
        private var dns = 0L
        private val hosts = HashMap<String, Long>()
        private val hidden = HashSet<String>()

        fun add(
            row: UidNameDetailRow,
            host: String,
            shareable: Boolean,
            confirmed: Boolean,
            outer: String?,
        ) {
            flows += row.flows
            up += row.up
            down += row.down
            if (row.failed) failed += row.flows
            if (!row.screenOn) screenOff.add(row.flows, row.up, row.down)
            when (row.src) {
                DomainSource.SNI_OUTER.wire -> {
                    uncertain += row.flows
                    if (confirmed) this.confirmed += row.flows
                    outer?.let { outerDns.merge(it, row.flows, Long::plus) }
                }

                DomainSource.DNS.wire -> {
                    dns += row.flows
                }
            }
            if (shareable) hosts.merge(host, row.flows, Long::plus) else hidden += host
        }

        /** The most used hosts when there are too many; names with an address in them are only counted. */
        fun build(): SnapshotDomain {
            val kept =
                hosts.entries
                    .sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
                    .take(SnapshotDomain.MAX_HOSTS)
                    .associate { it.key to it.value }
                    .toSortedMap()
            return SnapshotDomain(
                flows = flows,
                up = up,
                down = down,
                flowsFailed = failed,
                screenOff = screenOff.build(),
                uncertainFlows = uncertain,
                uncertainConfirmedFlows = confirmed,
                outerDns = outerDns,
                dnsFlows = dns,
                hosts = kept,
                hostsOmitted = hosts.size - kept.size + hidden.size,
            )
        }
    }

    private class HoursBuilder {
        val flows = LongArray(SnapshotHours.HOURS)
        val up = LongArray(SnapshotHours.HOURS)
        val down = LongArray(SnapshotHours.HOURS)

        fun build() = SnapshotHours(flows.toList(), up.toList(), down.toList())
    }

    companion object {
        /** Every time zone offset in use is a multiple of 15 minutes. */
        const val BUCKET_MS: Long = 15L * 60 * 1000
        private val COUNTRY = Regex("^[A-Z]{2}$")

        /** An IPv4 address written in a name (`ec2-1-2-3-4...`, `10.0.0.1.nip.io`, `...plex.direct`). */
        private val EMBEDDED_IPV4 =
            Regex("""(?<![0-9])[0-9]{1,3}[-.][0-9]{1,3}[-.][0-9]{1,3}[-.][0-9]{1,3}(?![0-9])""")

        private val UID_NAME = Regex("^uid:[0-9]+$")
        private val UID_SUFFIX = Regex(":([0-9]+)$")

        fun hasIpv4(name: String): Boolean = EMBEDDED_IPV4.containsMatchIn(name)

        /**
         * `getNameForUid` without what changes between devices and profiles:
         * the `:<uid>` suffix of a shared user id goes (`org.example.shared`);
         * system UIDs keep their app id (`android.uid.system:1000`, the same in
         * every profile). Null when the name says nothing but the UID.
         */
        fun stableName(
            uid: Int,
            name: String?,
        ): String? {
            if (name.isNullOrEmpty() || UID_NAME.matches(name)) return null
            val appId = uid % Uids.PER_USER_RANGE
            val match = UID_SUFFIX.find(name) ?: return name
            val number = match.groupValues[1].toLongOrNull()
            if (number != uid.toLong() && number != appId.toLong()) return name
            val base = name.substring(0, match.range.first)
            if (base.isEmpty()) return null
            return if (Uids.isSystem(uid)) "$base:$appId" else base
        }
    }
}
