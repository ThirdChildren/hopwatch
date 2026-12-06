// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.hopwatch.core.data.repo.AppIcons
import dev.hopwatch.core.data.repo.FlowRepository
import dev.hopwatch.core.model.App
import dev.hopwatch.core.model.CloseReason
import dev.hopwatch.core.model.DnsQuery
import dev.hopwatch.core.model.FlowId
import dev.hopwatch.core.model.Session
import dev.hopwatch.core.model.SessionEndReason
import dev.hopwatch.core.model.Uids
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import dev.hopwatch.core.model.Flow as FlowModel

/** What the detail reads; [FlowRepository] in the app, a fake in the tests. */
interface FlowDetailSource {
    fun observeFlow(id: Long): Flow<FlowModel?>

    suspend fun app(uid: Int): App?

    suspend fun session(id: Long): Session?

    suspend fun versionName(
        packageName: String,
        versionCode: Long,
    ): String?

    /** The DNS answers that may have named [flow], newest first, at most [limit]. */
    suspend fun dnsQueriesBefore(
        flow: FlowModel,
        limit: Int,
    ): List<DnsQuery>
}

sealed interface FlowDetailUiState {
    data object Loading : FlowDetailUiState

    /** Deleted by the retention, or a stale id after a restore. */
    data object NotFound : FlowDetailUiState

    data class Ready(
        val detail: FlowDetailModel,
    ) : FlowDetailUiState
}

/** The detail of one flow, formatted (ADR-062). */
data class FlowDetailModel(
    /** The same name as the row (domain, IP or "Encrypted name (ECH)"). */
    val title: String,
    val nameKind: NameKind,
    val app: String,
    val appInitial: String,
    val icon: ImageBitmap?,
    /** UID -1: Android did not say which app opened it (finding 45). */
    val unknownApp: Boolean,
    /** Every distinct name with its source (ADR-075); empty when only the IP is known. */
    val names: List<NameCandidateModel>,
    /** The names disagree: the detail says it shows them all. */
    val namesDisagree: Boolean,
    /** Only an ECH front: the name of the site travelled encrypted. */
    val encryptedName: Boolean,
    /** ClientHello with ECH: the GREASE note. */
    val ech: Boolean,
    val sections: List<DetailSection>,
    val dnsQueries: List<DnsQueryModel>,
    /** More answers than [dnsQueries] matched: the detail says only the newest are shown (finding 55). */
    val dnsTruncated: Boolean = false,
)

data class NameCandidateModel(
    val name: String,
    @param:StringRes val source: Int,
    /** Why the name is uncertain, deduced or a front; null for a name read from the connection. */
    val explanation: String?,
)

data class DetailSection(
    @param:StringRes val title: Int,
    val rows: List<DetailRow>,
)

data class DetailRow(
    @param:StringRes val label: Int,
    val value: String,
)

data class DnsQueryModel(
    val title: String,
    val details: String,
    val answers: String,
)

/**
 * Detail of one flow (docs/plans/M1.md §P9a): every column of `flows`
 * (source port included), the app, the session and the DNS answers that
 * contained the destination in the 30 s before the flow opened. The flow is
 * observed, so an open flow's counters follow the flushes while the screen is
 * visible; the rest is read again with it (a few indexed queries). The
 * duration of an open flow follows the clock at the precision shown
 * (finding 55): only that row changes, nothing is read again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FlowDetailViewModel(
    private val source: FlowDetailSource,
    private val icons: suspend (packageName: String) -> ImageBitmap?,
    private val texts: ConnectionsTexts,
    private val now: () -> Long = System::currentTimeMillis,
    computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val flowId = MutableStateFlow<Long?>(null)

    val uiState: StateFlow<FlowDetailUiState> =
        flowId
            .flatMapLatest { id ->
                if (id == null) {
                    flowOf(FlowDetailUiState.Loading)
                } else {
                    source
                        .observeFlow(id)
                        .transformLatest { flow ->
                            if (flow == null) {
                                emit(FlowDetailUiState.NotFound)
                                return@transformLatest
                            }
                            val detail = build(flow)
                            emit(FlowDetailUiState.Ready(detail))
                            // An open flow: its duration grows until the next flush brings a new row.
                            while (flow.endTs == null) {
                                delay(Durations.detailNextChangeMs(now() - flow.startTs).coerceIn(1, MAX_TICK_MS))
                                emit(FlowDetailUiState.Ready(detail.withDuration(duration(flow))))
                            }
                        }.onStart { emit(FlowDetailUiState.Loading) }
                }
            }.distinctUntilChanged()
            .flowOn(computeDispatcher)
            // replayExpiration 0: a detail opened later starts from Loading, never from the previous flow.
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(stopTimeoutMillis = 0, replayExpirationMillis = 0),
                FlowDetailUiState.Loading,
            )

    /** Shows the flow [id] (the list row tapped, or the id restored after a configuration change). */
    fun show(id: Long) {
        flowId.value = id
    }

    private suspend fun build(flow: FlowModel): FlowDetailModel {
        val app = if (flow.uid == Uids.UNKNOWN) null else source.app(flow.uid)
        val label = appLabel(flow.uid, app?.label, texts)
        val naming = FlowNaming.rowName(flow.domain, flow.domainSource, flow.dnsName, flow.echFront)
        val candidates = FlowNaming.candidates(flow)
        val dns = source.dnsQueriesBefore(flow, DNS_LIMIT + 1)
        return FlowDetailModel(
            title =
                naming.name ?: when (naming.kind) {
                    NameKind.ENCRYPTED -> texts.string(R.string.connections_name_encrypted)
                    else -> flow.dstIp
                },
            nameKind = naming.kind,
            app = label,
            appInitial = if (flow.uid == Uids.UNKNOWN) "?" else initialOf(label),
            icon = app?.packageName?.let { icons(it) },
            unknownApp = flow.uid == Uids.UNKNOWN,
            names = candidates.map(::candidateModel),
            namesDisagree = candidates.map { it.name }.distinct().size > 1,
            encryptedName = naming.kind == NameKind.ENCRYPTED,
            ech = flow.ech,
            sections =
                listOf(
                    appSection(flow, app),
                    connectionSection(flow),
                    trafficSection(flow),
                    contextSection(flow),
                    sessionSection(flow, source.session(flow.sessionId)),
                ),
            dnsQueries = dns.take(DNS_LIMIT).map { dnsModel(it, flow.startTs) },
            dnsTruncated = dns.size > DNS_LIMIT,
        )
    }

    private fun duration(flow: FlowModel): String = Durations.detail((flow.endTs ?: now()) - flow.startTs, texts)

    private fun FlowDetailModel.withDuration(text: String): FlowDetailModel =
        copy(
            sections =
                sections.map { section ->
                    if (section.rows.none { it.label == R.string.flow_detail_duration }) {
                        section
                    } else {
                        section.copy(
                            rows =
                                section.rows.map { row ->
                                    if (row.label == R.string.flow_detail_duration) row.copy(value = text) else row
                                },
                        )
                    }
                },
        )

    private fun candidateModel(candidate: NameCandidate): NameCandidateModel =
        when (candidate.source) {
            NameSource.TLS -> {
                NameCandidateModel(candidate.name, R.string.flow_detail_source_tls, null)
            }

            NameSource.HTTP -> {
                NameCandidateModel(candidate.name, R.string.flow_detail_source_http, null)
            }

            NameSource.ECH_OUTER -> {
                NameCandidateModel(
                    candidate.name,
                    R.string.flow_detail_source_ech_outer,
                    texts.string(R.string.flow_detail_explain_uncertain),
                )
            }

            NameSource.DNS -> {
                NameCandidateModel(
                    candidate.name,
                    R.string.flow_detail_source_dns,
                    texts.string(R.string.flow_detail_explain_dns),
                )
            }

            NameSource.ECH_FRONT -> {
                NameCandidateModel(
                    candidate.name,
                    R.string.flow_detail_source_ech_front,
                    texts.string(R.string.flow_detail_explain_front, candidate.name),
                )
            }

            NameSource.OTHER -> {
                NameCandidateModel(candidate.name, R.string.flow_detail_source_other, null)
            }
        }

    private suspend fun appSection(
        flow: FlowModel,
        app: App?,
    ): DetailSection {
        val version =
            flow.appVersionCode?.let { code ->
                val name = app?.packageName?.let { source.versionName(it, code) }
                if (name != null) texts.string(R.string.flow_detail_value_version, name, code) else code.toString()
            }
        return DetailSection(
            R.string.flow_detail_section_app,
            listOfNotNull(
                DetailRow(R.string.flow_detail_app_label, appLabel(flow.uid, app?.label, texts)),
                app?.packageName?.let { DetailRow(R.string.flow_detail_package, it) },
                app?.takeIf { it.packageName == null }?.let { DetailRow(R.string.flow_detail_system_name, it.name) },
                DetailRow(R.string.flow_detail_uid, flow.uid.toString()),
                DetailRow(
                    R.string.flow_detail_profile,
                    if (flow.uid == Uids.UNKNOWN) none() else Uids.userId(flow.uid).toString(),
                ),
                DetailRow(R.string.flow_detail_version, version ?: none()),
                app?.let { DetailRow(R.string.flow_detail_system, yesNo(it.isSystem)) },
            ),
        )
    }

    private fun connectionSection(flow: FlowModel) =
        DetailSection(
            R.string.flow_detail_section_connection,
            listOf(
                DetailRow(R.string.flow_detail_protocol, protocolName(flow.proto, texts)),
                DetailRow(R.string.flow_detail_src_port, flow.srcPort.toString()),
                DetailRow(R.string.flow_detail_dst_ip, flow.dstIp),
                DetailRow(R.string.flow_detail_dst_port, flow.dstPort.toString()),
                DetailRow(R.string.flow_detail_alpn, flow.alpn ?: none()),
                DetailRow(R.string.flow_detail_ech, yesNo(flow.ech)),
                DetailRow(R.string.flow_detail_country, flow.countryCode ?: none()),
                DetailRow(
                    R.string.flow_detail_asn,
                    flow.asn?.let { texts.string(R.string.flow_detail_value_asn, it) } ?: none(),
                ),
                DetailRow(R.string.flow_detail_as_org, flow.asOrg ?: none()),
                DetailRow(R.string.flow_detail_upstream, upstream(flow.upstream)),
                DetailRow(
                    R.string.flow_detail_close_reason,
                    flow.closeReason?.let(::closeReason) ?: texts.string(R.string.flow_detail_value_open),
                ),
                DetailRow(R.string.flow_detail_dial_error, flow.dialError?.let(::dialError) ?: none()),
            ),
        )

    private fun trafficSection(flow: FlowModel) =
        DetailSection(
            R.string.flow_detail_section_traffic,
            listOf(
                DetailRow(R.string.flow_detail_start, texts.dateTime(flow.startTs)),
                DetailRow(
                    R.string.flow_detail_end,
                    flow.endTs?.let(texts::dateTime) ?: texts.string(R.string.flow_detail_value_open),
                ),
                DetailRow(R.string.flow_detail_duration, duration(flow)),
                DetailRow(R.string.flow_detail_bytes_up, bytes(flow.bytesUp)),
                DetailRow(R.string.flow_detail_bytes_down, bytes(flow.bytesDown)),
            ),
        )

    private fun contextSection(flow: FlowModel) =
        DetailSection(
            R.string.flow_detail_section_context,
            listOf(
                DetailRow(
                    R.string.flow_detail_screen,
                    texts.string(if (flow.screenOn) R.string.flow_detail_value_screen_on else SCREEN_OFF),
                ),
                DetailRow(
                    R.string.flow_detail_foreground,
                    flow.appForeground?.let(::yesNo) ?: texts.string(R.string.flow_detail_value_foreground_unknown),
                ),
            ),
        )

    private fun sessionSection(
        flow: FlowModel,
        session: Session?,
    ) = DetailSection(
        R.string.flow_detail_section_session,
        listOf(
            DetailRow(R.string.flow_detail_session_id, flow.sessionId.toString()),
            DetailRow(R.string.flow_detail_flow_id, FlowId.engineId(flow.id).toString()),
            DetailRow(R.string.flow_detail_session_start, session?.startTs?.let(texts::dateTime) ?: none()),
            DetailRow(
                R.string.flow_detail_session_end,
                when (session) {
                    null -> none()
                    else -> session.endTs?.let(texts::dateTime) ?: texts.string(R.string.flow_detail_value_session_open)
                },
            ),
            DetailRow(
                R.string.flow_detail_session_end_reason,
                session?.endReason?.let(::sessionEnd) ?: none(),
            ),
            DetailRow(R.string.flow_detail_engine_version, session?.engineVersion?.ifEmpty { null } ?: none()),
            DetailRow(R.string.flow_detail_app_version, session?.appVersionName?.ifEmpty { null } ?: none()),
        ),
    )

    private fun dnsModel(
        query: DnsQuery,
        flowStart: Long,
    ): DnsQueryModel {
        val offset = flowStart - query.ts
        val details =
            listOfNotNull(
                texts.time(query.ts),
                if (offset >= 0) {
                    texts.string(R.string.flow_detail_dns_before, Durations.detail(offset, texts))
                } else {
                    texts.string(R.string.flow_detail_dns_after, Durations.detail(-offset, texts))
                },
                rcode(query.rcode),
                when (query.via) {
                    VIA_FAKE -> texts.string(R.string.flow_detail_dns_via_fake)
                    VIA_PASSIVE -> texts.string(R.string.flow_detail_dns_via_passive)
                    else -> query.via
                },
                if (query.origin == ORIGIN_ENGINE) texts.string(R.string.flow_detail_dns_origin_engine) else null,
                when (query.upstream) {
                    null -> null
                    UPSTREAM_DOT -> texts.string(R.string.flow_detail_dns_upstream_dot)
                    UPSTREAM_NETWORK -> texts.string(R.string.flow_detail_dns_upstream_network)
                    UPSTREAM_FALLBACK -> texts.string(R.string.flow_detail_dns_upstream_fallback)
                    else -> query.upstream
                },
                query.latencyMs?.let { texts.string(R.string.flow_detail_dns_latency, it) },
            ).joinToString(texts.string(R.string.connections_separator))
        return DnsQueryModel(
            title = texts.string(R.string.flow_detail_dns_title, query.qname, query.qtype),
            details = details,
            answers = texts.string(R.string.flow_detail_dns_answers, query.answers.joinToString(", ")),
        )
    }

    private fun rcode(value: Int): String =
        when (value) {
            RCODE_NOERROR -> texts.string(R.string.flow_detail_dns_rcode_ok)
            RCODE_SERVFAIL -> texts.string(R.string.flow_detail_dns_rcode_servfail)
            RCODE_NXDOMAIN -> texts.string(R.string.flow_detail_dns_rcode_nxdomain)
            else -> texts.string(R.string.flow_detail_dns_rcode_other, value)
        }

    private fun closeReason(reason: CloseReason): String =
        texts.string(
            when (reason) {
                CloseReason.FIN -> R.string.flow_detail_close_fin
                CloseReason.RST -> R.string.flow_detail_close_rst
                CloseReason.IDLE -> R.string.flow_detail_close_idle
                CloseReason.NETWORK_CHANGE -> R.string.flow_detail_close_network_change
                CloseReason.STOP -> R.string.flow_detail_close_stop
                CloseReason.ERROR -> R.string.flow_detail_close_error
                CloseReason.DIAL_FAILED -> R.string.flow_detail_close_dial_failed
                CloseReason.LOST -> R.string.flow_detail_close_lost
                CloseReason.OTHER -> R.string.flow_detail_close_other
            },
        )

    /** The engine's error classes (`dialErrorsBy`); a class added later is shown as it is. */
    private fun dialError(value: String): String =
        when (value) {
            "refused" -> texts.string(R.string.flow_detail_dial_refused)
            "timeout" -> texts.string(R.string.flow_detail_dial_timeout)
            "unreachable" -> texts.string(R.string.flow_detail_dial_unreachable)
            "permission" -> texts.string(R.string.flow_detail_dial_permission)
            "protect" -> texts.string(R.string.flow_detail_dial_protect)
            "other" -> texts.string(R.string.flow_detail_dial_other)
            else -> value
        }

    private fun sessionEnd(reason: SessionEndReason): String =
        texts.string(
            when (reason) {
                SessionEndReason.STOP -> R.string.flow_detail_session_stop
                SessionEndReason.REVOKE -> R.string.flow_detail_session_revoke
                SessionEndReason.FATAL -> R.string.flow_detail_session_fatal
                SessionEndReason.LOST -> R.string.flow_detail_session_lost
                SessionEndReason.OTHER -> R.string.flow_detail_session_other
            },
        )

    private fun upstream(value: String): String =
        if (value == FlowModel.UPSTREAM_DIRECT) texts.string(R.string.flow_detail_value_upstream_direct) else value

    private fun bytes(value: Long): String =
        texts.string(R.string.flow_detail_value_bytes, texts.bytes(value), texts.number(value))

    private fun yesNo(value: Boolean): String =
        texts.string(if (value) R.string.flow_detail_value_yes else R.string.flow_detail_value_no)

    private fun none(): String = texts.string(R.string.flow_detail_value_none)

    companion object {
        private const val VIA_FAKE = "fake"
        private const val VIA_PASSIVE = "passive"
        private const val ORIGIN_ENGINE = "engine"
        private const val UPSTREAM_DOT = "dot"
        private const val UPSTREAM_NETWORK = "network"
        private const val UPSTREAM_FALLBACK = "fallback"
        private const val RCODE_NOERROR = 0
        private const val RCODE_SERVFAIL = 2
        private const val RCODE_NXDOMAIN = 3
        private val SCREEN_OFF = R.string.flow_detail_value_screen_off

        /** DNS answers shown in the detail (the newest). */
        const val DNS_LIMIT: Int = 20

        /** Longest wait of the duration of an open flow (a wall clock that jumps). */
        private const val MAX_TICK_MS = 60_000L

        // Manual wiring (ADR-049).
        fun factory(
            repository: FlowRepository,
            icons: AppIcons<ImageBitmap>,
        ): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    val app = checkNotNull(this[APPLICATION_KEY])
                    icons.watchPackages(app)
                    FlowDetailViewModel(
                        source = RepositoryDetailSource(repository),
                        icons = icons::get,
                        texts = AndroidConnectionsTexts(app),
                    )
                }
            }
    }
}

private class RepositoryDetailSource(
    private val repository: FlowRepository,
) : FlowDetailSource {
    override fun observeFlow(id: Long): Flow<FlowModel?> = repository.observeFlow(id)

    override suspend fun app(uid: Int): App? = repository.app(uid)

    override suspend fun session(id: Long): Session? = repository.session(id)

    override suspend fun versionName(
        packageName: String,
        versionCode: Long,
    ): String? = repository.versionName(packageName, versionCode)

    override suspend fun dnsQueriesBefore(
        flow: FlowModel,
        limit: Int,
    ): List<DnsQuery> = repository.dnsQueriesBefore(flow, limit)
}
