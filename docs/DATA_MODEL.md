# Modello dati (Room)

Schema esportato in `android/core/data/schemas/` (`exportSchema = true`), Room 3 con `AndroidSQLiteDriver` (ADR-044). **Versione 1** fino al gate G1 di `docs/plans/M1.md` (§6.2): lì `SchemaFreezeTest` fissa l'`identityHash` e da quel momento ogni modifica richiede una versione nuova con una migrazione testata (`MigrationTestHelper`). Mai `fallbackToDestructiveMigration`. Il DB sta nello storage interno, escluso da backup e trasferimento tra dispositivi (regola d'oro 6).

Convenzioni: timestamp in **ms epoch UTC**; nessuna foreign key (la retention cancella flussi e query senza toccare sessioni e app, nessuna cascata); un solo writer (`EventIngestor`, `Dispatchers.IO.limitedParallelism(1)`) con flush a batch in transazione.

Ingestione (P8a, ADR-073): `EventIngestor` fonde in memoria gli eventi di un flusso e scrive una transazione per flush (1 s dopo il primo evento nel buffer a schermo acceso, 10 s a schermo spento, subito a 500 eventi, a fine sessione). Un flusso già scritto viene poi aggiornato con `COALESCE` (le colonne assenti dall'evento restano invariate, i contatori non scendono mai). La riga di `sessions` nasce all'avvio della VPN o con il primo evento. A fine sessione i flussi aperti si chiudono con `lost`; all'avvio dell'app le sessioni rimaste aperte si chiudono con `lost` all'ultimo istante noto (inizio della sessione, ultimo inizio o fine di flusso, ultima query; gli istanti dei `flow_update` non sono salvati, quindi è un limite inferiore). Le enumerazioni si salvano come testo del formato degli eventi. Lo schema esportato in `android/core/data/schemas/` deve coincidere con quello committato (`make check-schemas`, in `make ci`).

## Schema di M1 (versione 1)

### `sessions`
Una riga per esecuzione del motore (avvio della VPN).

| campo | tipo | note |
|---|---|---|
| id | INT PK auto | |
| startTs | INT ms | |
| endTs | INT ms? | `null` finché la sessione è aperta |
| engineVersion | TEXT | `Version()` del motore |
| appVersionName | TEXT | versione di HopWatch |
| endReason | TEXT? | `stop`, `revoke`, `fatal`, `lost` (sessione trovata aperta all'avvio dell'app) |

### `apps`
| campo | tipo | note |
|---|---|---|
| uid | INT PK | UID Android (include il profilo: `uid / 100000`) |
| packageName | TEXT? | `null` per gli UID di sistema o condivisi senza package unico |
| name | TEXT | `PackageManager.getNameForUid` (es. `android.uid.system:1000`) |
| label | TEXT | etichetta mostrata |
| userId | INT | profilo |
| isSystem | BOOL | `uid % 100000` < 10000 o `FLAG_SYSTEM` |
| firstSeen | INT ms | `startTs` del primo flusso scritto, mai aggiornato |

Una riga per UID visto in un flusso (mai per UID -1), scritta al flush dal writer dell'ingestor (ADR-076). `packageName` solo se l'UID ha un solo package; per un `sharedUserId` `null`, con l'etichetta del primo package in ordine alfabetico; per gli UID di sistema `label` = `name`. Una ricerca su `PackageManager` fallita per un errore binder non va in cache e non sostituisce mai una riga che ha un package con una che non ce l'ha. La cache UID→app (2048 voci) si svuota a `PACKAGE_ADDED/REPLACED/REMOVED` e a ogni avvio della VPN.

### `app_versions`
| campo | tipo | note |
|---|---|---|
| packageName | TEXT | PK composta (packageName, versionCode) |
| versionCode | INT | |
| versionName | TEXT | |
| firstSeen | INT ms | primo flusso scritto con questa versione |

Una riga per versione vista; per i `sharedUserId` una per package; nessuna per gli UID di sistema. `flows.appVersionCode` = `longVersionCode` al flush, `null` per UID -1, UID di sistema e `sharedUserId` (ADR-076).

### `flows`
| campo | tipo | note |
|---|---|---|
| id | INT PK | `sessionId shl 32 or idDelMotore` |
| sessionId | INT | |
| uid | INT | -1 = sconosciuto |
| appVersionCode | INT? | versione al momento del flusso |
| proto | INT | 6 (TCP), 17 (UDP) |
| srcPort | INT | porta dell'app nel TUN |
| dstIp | TEXT | |
| dstPort | INT | |
| domain | TEXT? | |
| domainSrc | TEXT | `sni`, `http`, `sni_outer` (nome esterno di un ClientHello con ECH che non è un fronte noto; precedenza sul DNS, ADR-075), `dns`, `none` (`quic` da M2) |
| dnsName | TEXT? | nome della cache IP→nome del motore per `dstIp`, sempre conservato anche se `domain` viene da un'altra sorgente (ADR-075) |
| alpn | TEXT? | primo ALPN del ClientHello |
| ech | BOOL | ClientHello con ECH |
| sniOuter | TEXT? | `server_name` esterno di un ClientHello con ECH, sempre conservato (anche quando è un fronte; ADR-075) |
| echFront | TEXT? | nome esterno riconosciuto come fronte ECH noto (tabella curata del motore o `public_name` ECH; di solito non la destinazione; ADR-066, ADR-075) |
| cc | TEXT? | paese (ISO 3166-1 alpha-2) |
| asn | INT? | |
| asOrg | TEXT? | organizzazione dell'ASN |
| startTs | INT ms | = `flow_open.ts`, arrivo del primo pacchetto del flusso (SYN o primo datagramma), ms epoch UTC |
| endTs | INT ms? | `null` se aperto |
| bytesUp / bytesDown | INT | contatori assoluti dell'ultimo evento |
| screenOn | BOOL | stato dello schermo a `startTs`, dalla cronologia di `ScreenState` (ultimi 64 cambi, receiver `SCREEN_ON/OFF` più `isInteractive` all'avvio della VPN; ADR-045, ADR-077) |
| appForeground | BOOL? | a `startTs` (ADR-045, ADR-077): `null` senza "Accesso all'utilizzo" (impostazione di HopWatch spenta, default, o permesso non concesso; riletto al più ogni 30 s e al ritorno nelle Impostazioni); 0 con lo schermo spento a `startTs` (certo, senza interrogare `UsageStatsManager`); altrimenti 1 se un package dell'UID aveva un'activity in RESUMED a `startTs`, 0 se no; `null` se la cronologia non sa (nessun RESUMED nei 30 minuti iniziali, UID senza package visibili, errore) |
| upstream | TEXT | `direct` (`wireguard` da M5) |
| closeReason | TEXT? | `fin`, `rst`, `idle`, `network_change`, `stop`, `error`, `dial_failed` (motore) e `lost` (Kotlin); UDP mai `fin`/`rst` (ADR-063) |
| dialError | TEXT? | con `dial_failed`: `refused`, `timeout`, `unreachable`, `permission`, `other`, `protect` |

Indici: `(startTs)`, `(uid, startTs)`, `(domain)`, `(dstIp)`, `(cc, startTs)`, `(endTs, startTs)`, `(sessionId)`. Le query della lista hanno **sempre** un intervallo (default 24 h).

Letture delle liste (P9a, ADR-080): `flows` con `LEFT JOIN apps` (etichetta e package; null per UID -1 e per UID senza riga). Live: `endTs IS NULL ORDER BY startTs DESC, id DESC LIMIT 500` (indice `(endTs, startTs)`), riemessa a ogni scrittura. Storico: `startTs >= :from AND startTs < :to AND (:includeFailed OR closeReason IS NOT 'dial_failed')` (indice `(startTs)`), `PagingSource` di `room3-paging`. Dettaglio: query DNS correlate = righe di `dns_queries` con `ts` tra `startTs − 30 s` e `startTs + 1 s` (indice `(ts)`) il cui `answers` contiene l'IP di destinazione (`instr` sul letterale JSON, poi confronto esatto), al massimo 20.

Filtri delle liste (P9b, ADR-090): Live e Storico usano una sola query ciascuna in `FlowDao` (`LIVE_SQL`, `HISTORY_SQL`) con filtri opzionali: `uid`, `cc`, `proto` e un nome (`LIKE` con escape `\` su `domain`, `dnsName`, `sniOuter`, `echFront`; `%`, `_` e `\` letterali). Lo Storico ha sempre l'intervallo `startTs >= :fromTs AND startTs < :toTs` (preset: `toTs` = `Long.MAX_VALUE`; giorni scelti: mezzanotti locali, fine esclusa) e nasconde i `dial_failed` salvo richiesta. Piano verificato da `ConnectionsQueryPlanTest` (BundledSQLiteDriver, DB vuoto e dopo ANALYZE): Storico su `index_flows_startTs`, senza ordinamento né scansione; Live su `index_flows_endTs_startTs`. I filtri `(:x IS NULL OR col = :x)` non usano `(uid, startTs)` né `(cc, startTs)`. I menu App e Paese (`appsBetween`, `countriesBetween`) leggono solo l'intervallo corrente (indice `startTs`, oppure skip-scan coprente dopo ANALYZE). Lo Storico usa la paginazione per chiave `(startTs, id)` in ordine decrescente (P9c, ADR-092, ADR-098): prima pagina `ORDER BY startTs DESC, id DESC LIMIT n` nell'intervallo; pagina successiva `startTs >= :fromTs AND startTs <= :ts AND (startTs < :ts OR id < :id)`; pagina precedente, verso le righe più nuove, `startTs >= :ts AND startTs < :toTs AND (startTs > :ts OR id > :id) ORDER BY startTs ASC, id ASC`. Tutte entrano nell'indice `(startTs)` alla chiave (`flows.id` è il rowid, già nell'indice: nessun ordinamento; seek verificato sul bytecode di `EXPLAIN` con la SQLite bundled). Mai `COUNT` né `OFFSET` (verificato da `HistoryPagingTest` e `ConnectionsQueryPlanTest`); l'invalidazione di Room arriva alla lista al massimo una volta ogni 5 s (ADR-089). Nessun indice nuovo.

Nessun contatore di pacchetti (il forwarder lavora sugli stream, ADR-040). Per l'HTTP in chiaro solo il nome da `Host`, mai path o metodo (ADR-042).

### `dns_queries`
| campo | tipo | note |
|---|---|---|
| id | INT PK auto | |
| sessionId | INT | |
| ts | INT ms | |
| qname | TEXT | nome chiesto |
| qtype | TEXT | `A`, `AAAA`, `HTTPS`, ... |
| rcode | INT | |
| answers | TEXT | JSON, al massimo 16 elementi |
| ttl | INT | |
| uid | INT? | UID attribuito |
| uidSrc | TEXT | `owner` (da `OwnerUID`, solo UID di app; con `via = passive` l'UID del flusso, affidabile anche se di sistema, ADR-086), `correlated` (primo flusso verso un IP della risposta entro 30 s, ADR-039), `none` |
| via | TEXT | `fake` (DNS fittizio) o `passive` (risposta osservata su un flusso UDP/53) |
| upstream | TEXT? | con `via = fake`: `dot`, `network`, `fallback` (ADR-051); per una risposta del motore il percorso dell'errore, `dot` o `network` (`null` per `overload`, ADR-086); `null` per `passive` |
| origin | TEXT | `resolver` (risposta di un resolver, anche un `NXDOMAIN` del filtro di Quad9), `engine` (costruita dal motore per un errore), `block` (blocco di HopWatch, M5; mai in M1) — ADR-051 |
| latencyMs | INT? | |
| flowId | INT? | `flows.id` (`sessionId shl 32 or id del motore`) del flusso UDP/53 di una risposta `via = passive`; `null` per `fake` (ADR-086) |
| err | TEXT? | esito (ADR-086): `nxdomain` (NXDOMAIN del resolver, anche un blocco del filtro di Quad9), `no_servers` (nessun resolver disponibile), `overload` (motore sovraccarico), `dot_<classe>` (errore o timeout del DoT: `timeout`, `tls_verify`, `tls_handshake`, `refused`, `unreachable`, `permission`, `protect`, `other`), `network_<classe>` (stesse classi, DNS della rete in chiaro), `block` (riservato ai blocchi di HopWatch, M5; mai in M1); classe sconosciuta di un motore più recente salvata così com'è (`[a-z0-9_]`, ≤ 32 caratteri, altrimenti `other`); `null` per una risposta del resolver con `rcode` ≠ 3 (il valore è in `rcode`) |

Indici: `(ts)`, `(qname)` (nessun indice su `flowId`, ADR-086).

Schema versione 1 rigenerato in P7b con `flowId` ed `err` (identityHash `333aac217b17164aa5f91fb220a8a0fd`); `err` calcolato da `DnsOutcome.of` (`:core:data`, ingest) secondo ADR-086; per `via = passive` con `uid ≥ 0` `uidSrc = owner` e nessuna correlazione.

### `ech_public_names` (ADR-075)
`public_name` ECH imparati dai record DNS `HTTPS`/`SVCB` (campo `ech` degli eventi `dns`), ripassati al motore a ogni `Start` (chiave `echFronts`) perché i fronti restino riconosciuti dopo un riavvio. La tabella curata dei fronti sta nel motore, non qui.

| campo | tipo | note |
|---|---|---|
| name | TEXT PK | nome DNS validato dal motore |
| firstSeen | INT ms | prima risposta che lo pubblica |
| lastSeen | INT ms | ultima risposta che lo pubblica (upsert dall'ingestor) |

Upsert nella transazione del flush (insert IGNORE, poi `firstSeen = MIN`, `lastSeen = MAX`: SQLite 3.22 dell'API 29 non ha UPSERT). Si salvano solo nomi `[a-z0-9._-]` di 1–253 caratteri, al massimo 16 per evento; gli scarti si contano in `echNamesDropped` (riga `ingest:` di `dumpsys`). A ogni avvio della VPN si passano i nomi con `lastSeen` negli ultimi min(retention, 30) giorni, dal più recente, al massimo 1024 e 32 KiB di JSON; la lettura ha un timeout di 500 ms e non ritarda mai l'avvio (lista vuota su errore o timeout). Mai nello snapshot né in un export.

### `reference_snapshots` (scheda 11)
| campo | tipo | note |
|---|---|---|
| id | INT PK auto | |
| name | TEXT | scelto dall'utente |
| status | TEXT | `recording`, `complete`, `imported` |
| fromTs / toTs | INT ms | periodo (per `recording`, `toTs` = fine prevista) |
| createdTs | INT ms? | creazione dello snapshot |
| userId | INT | profilo |
| json | TEXT? | snapshot `hopwatch-snapshot-v1` (scheda 11), `null` durante la registrazione |

Uso (P10a, schema invariato): `status` `recording` (con `json` null), `complete` o `imported`; per una registrazione `toTs` è la fine prevista; `createdTs` alla creazione o all'import; `json` è lo snapshot canonico. Il JSON può superare il `CursorWindow` del driver Android (~2 MB per riga, verificato con 13,8 MB sull'emulatore): si legge sempre a pezzi con `substr(json, start, 262144)` dentro una transazione di lettura (`SnapshotDao.info` + `jsonChunk`), mai con un `SELECT json` intero nel codice dell'app. Alla creazione e all'import uno snapshot non reimportabile (oltre 20 MiB o oltre il limite dei token) non si salva (ADR-085). La creazione scrive in `flows.cc/asn/asOrg` i valori di `LookupGeo` per i flussi pubblici del periodo che ne erano privi, sotto il lock dell'ingestor, in modo idempotente (`COALESCE`; `asOrg` solo se coerente con l'`asn`). SharedPreferences `snapshot_state`: id della registrazione già notificata.

### Crescita stimata
Riga di `flows` ≈ 200 B più i 7 indici ≈ 400 B; `dns_queries` ≈ 230 B con gli indici. In 7 giorni: 6–17 MB per il telefono pulito, ≈ 35 MB con uso intenso; allarme (UI e `dumpsys`) a 200 MB. La misura vera è in P12 di M1. Il file SQLite non si riduce dopo le cancellazioni (niente `auto_vacuum` in M1).

## Retention (M1, ADR-044)
- `flows` e `dns_queries`: 30 giorni di default, configurabili 7–365.
- Job nel writer dell'ingestor (ADR-078): all'avvio del processo (dopo il recupero delle sessioni, anche con la VPN spenta), a ogni inizio di sessione, a un flush se sono passate 24 h dall'ultima esecuzione **riuscita** (o se l'orologio è tornato indietro) e subito quando l'utente cambia i giorni; se una run è in corso ne segue un'altra con i giorni riletti; dopo un errore si ritenta non prima di 1 h. Blocchi di 5000 righe, ciascuno con il lock dell'ingestor; solo flussi chiusi (`endTs` non null). Nessun WorkManager né timer.
- `cutoff = now − giorni`; durante una registrazione di riferimento attiva non si cancellano i flussi con `startTs` e le query DNS con `ts` in `[MIN(fromTs), MAX(toTs))` delle registrazioni `recording` (ADR-084): `startTs < :cutoff AND (startTs < :keepFrom OR startTs >= :keepTo)`. Una registrazione mai creata non blocca la retention dopo la sua fine prevista.
- `ech_public_names`: righe con `lastSeen` più vecchio di min(giorni di retention, 30) cancellate dallo stesso job (ADR-075), anche durante una registrazione di riferimento.
- `sessions`, `apps`, `app_versions`, `reference_snapshots`: non toccate dalla retention; le elimina l'utente con "Elimina tutti i dati" (Impostazioni, P10a, ADR-078 aggiornamento del 2026-12-05), a cui rimanda il testo della retention. L'azione, solo con la VPN ferma e sotto il lock dell'ingestor (rifiutata se una run è viva), svuota `flows`, `dns_queries`, `sessions`, `apps`, `app_versions`, `ech_public_names`, `reference_snapshots` e `sqlite_sequence` (gli id ripartono da 1) in una transazione, poi `wal_checkpoint(TRUNCATE)`, `VACUUM` e di nuovo un checkpoint; azzera `snapshot_state` e dimentica la cronologia in memoria delle app in primo piano. Le impostazioni restano. Il file SQLite si riduce solo con questa azione, non con la retention.

## Tabelle previste nelle milestone successive
Non esistono nella versione 1: arrivano ciascuna con una versione nuova dello schema e una migrazione.

### `ip_info` (cache geo, M2)
| ip TEXT PK | cc | city | lat | lon | acc | asn | org | ixp | company | jurisdiction | plausibility | updatedTs |

`plausibility`: `plausible|implausible|unknown`, calcolata con il punto di casa corrente e il miglior RTT (scheda 02). In M1 paese e ASN stanno nei flussi. Con M2 anche `flows.rttMinMs` (RTT passivo).

### `traces` e `trace_hops` (M3)
- `traces`: id, dstIp, ts, mode (`direct`/`wireguard`), reached, hopCount, triggeredBy (`user`/`auto`).
- `trace_hops`: traceId, ttl, ip?, rttMs (JSON), cc, city, lat, lon, acc, asn, org, ixp, rdns, rdnsHint.

### `flows.isStun` (M4)
Flag dei flussi con STUN (scheda 04).

### `alerts` (M4+)
| id | ts | type | severity | uid | title | body | action (JSON: deep link) | evidence (JSON: flow ids) | state (`new`/`seen`/`dismissed`/`normal`) |

### `baselines` (scheda 05)
Statistiche per app e metrica: `uid`, `metric` (`domain_set`, `country_set`, `asn_set`, `hourly_bytes_up`, `hourly_bytes_down`, `screen_off_up`, `ratio_up_down`), `windowDays`, `valueJson`, `learnedSince`, `updatedTs`.

### `version_snapshots` (scheda 06)
`packageName`, `versionCode`, `domainsJson`, `asnsJson`, `countriesJson`, `fromTs`, `toTs`.

### `permission_events` (Shizuku, opzionale, scheda 08)
`id`, `ts`, `packageName`, `op` (`FINE_LOCATION`, `COARSE_LOCATION`, `CAMERA`, `RECORD_AUDIO`), `durationMs?`, `source` (`appops`).

### `daily_aggregates`
Per giorno, app, dominio, paese e azienda: `bytesUp`, `bytesDown`, `flows`, `screenOffBytes`. Sopravvivono alla retention dei flussi grezzi. Non in M1: la retention di 30 giorni copre la finestra dello snapshot.

### `apps.category`
`voip`, `browser`, `system`, `gplay_sandboxed`, ... (con le schede 05 e 07).

Retention prevista per queste tabelle: `trace_hops` come i flussi; `daily_aggregates`, `alerts`, `version_snapshots`: 1 anno o finché l'utente non le elimina.
