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
| firstSeen | INT ms | |

### `app_versions`
| campo | tipo | note |
|---|---|---|
| packageName | TEXT | PK composta (packageName, versionCode) |
| versionCode | INT | |
| versionName | TEXT | |
| firstSeen | INT ms | primo flusso visto con questa versione (o `PACKAGE_REPLACED`) |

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
| screenOn | BOOL | all'apertura (ADR-045); fino a P8b stato al momento della scrittura, da P8b stato a `startTs` |
| appForeground | BOOL? | all'apertura; `null` senza "Accesso all'utilizzo" |
| upstream | TEXT | `direct` (`wireguard` da M5) |
| closeReason | TEXT? | `fin`, `rst`, `idle`, `network_change`, `stop`, `error`, `dial_failed` (motore) e `lost` (Kotlin); UDP mai `fin`/`rst` (ADR-063) |
| dialError | TEXT? | con `dial_failed`: `refused`, `timeout`, `unreachable`, `permission`, `other`, `protect` |

Indici: `(startTs)`, `(uid, startTs)`, `(domain)`, `(dstIp)`, `(cc, startTs)`, `(endTs, startTs)`, `(sessionId)`. Le query della lista hanno **sempre** un intervallo (default 24 h).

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
| uidSrc | TEXT | `owner` (da `OwnerUID`, solo UID di app), `correlated` (primo flusso verso un IP della risposta entro 30 s, ADR-039), `none` |
| via | TEXT | `fake` (DNS fittizio) o `passive` (risposta osservata su un flusso UDP/53) |
| upstream | TEXT? | con `via = fake`: `dot`, `network`, `fallback` (ADR-051); `null` per `passive` o per una risposta del motore |
| origin | TEXT | `resolver` (risposta di un resolver, anche un `NXDOMAIN` del filtro di Quad9), `engine` (costruita dal motore per un errore), `block` (blocco di HopWatch, M5; mai in M1) — ADR-051 |
| latencyMs | INT? | |

Indici: `(ts)`, `(qname)`.

### `ech_public_names` (ADR-075)
`public_name` ECH imparati dai record DNS `HTTPS`/`SVCB` (campo `ech` degli eventi `dns`), ripassati al motore a ogni `Start` (chiave `echFronts`) perché i fronti restino riconosciuti dopo un riavvio. La tabella curata dei fronti sta nel motore, non qui.

| campo | tipo | note |
|---|---|---|
| name | TEXT PK | nome DNS validato dal motore |
| firstSeen | INT ms | prima risposta che lo pubblica |
| lastSeen | INT ms | ultima risposta che lo pubblica (upsert dall'ingestor) |

A `Start` si passano i nomi più recenti per `lastSeen`, al massimo 1024 e 32 KiB di JSON. Mai nello snapshot né in un export.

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

### Crescita stimata
Riga di `flows` ≈ 200 B più i 7 indici ≈ 400 B; `dns_queries` ≈ 230 B con gli indici. In 7 giorni: 6–17 MB per il telefono pulito, ≈ 35 MB con uso intenso; allarme (UI e `dumpsys`) a 200 MB. La misura vera è in P12 di M1. Il file SQLite non si riduce dopo le cancellazioni (niente `auto_vacuum` in M1).

## Retention (M1, ADR-044)
- `flows` e `dns_queries`: 30 giorni di default, configurabili 7–365.
- Job nel writer al massimo una volta ogni 24 h e all'avvio di una sessione, a blocchi di 5000 righe; nessun WorkManager.
- `cutoff = min(now − giorni, inizio della registrazione di riferimento attiva)`: durante una registrazione non si cancella nulla del periodo.
- `ech_public_names`: righe con `lastSeen` più vecchio di min(giorni di retention, 30) cancellate dallo stesso job (ADR-075), anche durante una registrazione di riferimento.
- `sessions`, `apps`, `app_versions`, `reference_snapshots`: non toccate dalla retention (le elimina l'utente).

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
