# Modello dati (Room)

Schema esportato in `android/core/data/schemas/` (`exportSchema = true`). Ogni modifica richiede una migrazione testata.

## Entità

### `apps`
| campo | tipo | note |
|---|---|---|
| uid | INT PK | UID Android (include l'id del profilo: `uid / 100000`) |
| packageName | TEXT | `null` per gli UID condivisi o di sistema |
| label | TEXT | |
| userId | INT | profilo |
| isSystem | BOOL | |
| category | TEXT | `voip`, `browser`, `system`, `gplay_sandboxed`, ... |
| firstSeen | INT ms | |

### `app_versions`
| campo | tipo | note |
|---|---|---|
| packageName | TEXT | PK composta (packageName, versionCode) |
| versionCode | INT | |
| versionName | TEXT | |
| installedAt | INT ms | da `ACTION_PACKAGE_REPLACED` o dal primo avvistamento |

### `flows`
| campo | tipo | note |
|---|---|---|
| id | INT PK | id del motore + prefisso della sessione |
| sessionId | INT | avvio VPN |
| uid | INT FK→apps | -1 = sconosciuto |
| appVersionCode | INT | versione al momento del flusso |
| proto | INT | 6/17/1/58 |
| srcPort | INT | |
| dstIp | TEXT | |
| dstPort | INT | |
| domain | TEXT? | |
| domainSrc | TEXT | dns/sni/quic/none |
| alpn | TEXT? | |
| startTs / endTs | INT ms | `endTs` null se aperto |
| bytesUp / bytesDown | INT | |
| pktsUp / pktsDown | INT | |
| rttMinMs | REAL? | RTT passivo |
| screenOn | BOOL | all'apertura |
| appForeground | BOOL | all'apertura |
| upstream | TEXT | direct/wireguard |
| isStun | BOOL | |
| closeReason | TEXT? | |

Indici: `(uid, startTs)`, `(dstIp)`, `(domain)`, `(startTs)`.

### `ip_info` (cache geo)
| ip TEXT PK | cc | city | lat | lon | acc | asn | org | ixp | company | jurisdiction | plausibility | updatedTs |

`plausibility`: `plausible|implausible|unknown`, calcolata con il punto di casa corrente e il miglior RTT (vedi la scheda 02).

### `dns_queries`
| id | ts | qname | qtype | answers (JSON) | rcode | ttl |

### `traces` e `trace_hops`
- `traces`: id, dstIp, ts, mode (`direct`/`wireguard`), reached, hopCount, triggeredBy (`user`/`auto`).
- `trace_hops`: traceId, ttl, ip?, rttMs (JSON), cc, city, lat, lon, acc, asn, org, ixp, rdns, rdnsHint.

### `alerts`
| id | ts | type | severity | uid | title | body | action (JSON: deep link) | evidence (JSON: flow ids) | state (`new`/`seen`/`dismissed`/`normal`) |

### `baselines`
Statistiche per app e metrica:
- `uid`, `metric` (`domain_set`, `country_set`, `asn_set`, `hourly_bytes_up`, `hourly_bytes_down`, `screen_off_up`, `ratio_up_down`), `windowDays`, `valueJson`, `learnedSince`, `updatedTs`.

### `version_snapshots`
- `packageName`, `versionCode`, `domainsJson`, `asnsJson`, `countriesJson`, `fromTs`, `toTs`.

### `permission_events` (Shizuku, opzionale)
- `id`, `ts`, `packageName`, `op` (`FINE_LOCATION`, `COARSE_LOCATION`, `CAMERA`, `RECORD_AUDIO`), `durationMs?`, `source` (`appops`).

### `daily_aggregates`
Per giorno, app, dominio, paese e azienda: `bytesUp`, `bytesDown`, `flows`, `screenOffBytes`. Sopravvivono alla retention dei flussi grezzi.

### `reference_snapshots` (scheda 11)
- `id`, `name`, `createdTs`, `deviceLabel`, `userId`, `json` (formato di export), `imported` (bool).

## Retention
- `flows`, `dns_queries`, `trace_hops`: 30 giorni (configurabile 1–365).
- `daily_aggregates`, `alerts`, `version_snapshots`, `reference_snapshots`: 1 anno o finché l'utente non le elimina.
- Il job di retention gira una volta al giorno, con il telefono in carica se possibile.
