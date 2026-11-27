# 01 — Cattura e attribuzione

**Milestone**: M0 (forwarding), M1 (analisi), M2 (QUIC), M8 (PCAP) · **Agenti**: go-engine, android-app

## Obiettivo
Vedere ogni connessione IP del profilo corrente con app, destinazione, nome, volumi e contesto, senza rompere la rete.

## Comportamento
- Pulsante Avvia/Ferma più tile Quick Settings. Notifica persistente con "N connessioni attive · X MB oggi".
- Lista connessioni live: icona dell'app, dominio (o IP), bandiera del paese, organizzazione, ↑/↓, durata, badge (🌙 schermo spento, ⚠ avviso, 🔒 tracker).
- Dettaglio del flusso: tutti i campi di `flows` più geo, plausibilità, eventi correlati, pulsante "Mostra sulla mappa" e "Traccia percorso".

## Design tecnico
- Builder VPN: vedi `.claude/agents/android-app.md`. Il DNS fittizio `10.111.222.2` forza le query delle app verso il motore (da M1).
- **M0 (solo forwarding, piano in `docs/plans/M0.md`)**: nessun `addDnsServer`, le query DNS passano come traffico normale (ADR-013); TCP "dial-first" con RST se l'upstream fallisce (ADR-012); UDP con un socket upstream per 5-tupla (ADR-019); l'app non si esclude dalla propria VPN (ADR-014); foreground service `systemExempted` (ADR-011); ICMP non inoltrato e nessuna risposta sintetica agli echo; multicast e broadcast scartati (`nonUnicastDropped`). Dettagli dell'implementazione in ADR-027: timeout di inattività 2 h per TCP e 60 s per UDP (10 s sulla porta 53), al massimo 4096 associazioni UDP, errore fatale del TUN → `engine_error` e stop. Tutti i socket in uscita passano da `internal/upstream` e sono protetti prima di `connect()` (ADR-028).
- **UID**: `getConnectionOwnerUid(proto, local, remote)` con local = IP/porta sorgente dell'app nel TUN e remote = destinazione originale. Cache per flusso. Per UDP lo si chiama sul primo pacchetto.
- **Dominio**, in ordine di affidabilità:
  1. SNI dal TLS ClientHello (TCP);
  2. SNI dal QUIC Initial (UDP 443, v1 RFC 9000/9001 e v2 RFC 9369);
  3. cache DNS IP→nome (l'ultima risposta che conteneva quell'IP, entro il TTL esteso);
  4. nessuno.
- **HTTP in chiaro** (porta 80): estrarre `Host` e metodo + path (troncato a 128 caratteri). Utile e raro.
- **Contesto** (Kotlin): `screenOn` e `appForeground` al momento dell'apertura.
- **PCAP** (M8): writer nel motore con snaplen configurabile; file in storage privato e condivisione tramite SAF su azione dell'utente.

## Privacy
- Niente payload salvati, tranne con il PCAP esplicito.
- Il path HTTP è troncato e si può disattivare.

## Limiti
- DNS attribuito all'app per correlazione, non in modo diretto (le query arrivano da `netd`).
- ECH e Private DNS in modalità "nome host" riducono i domini visibili (vedi `THREAT_MODEL.md`).

## Criteri di accettazione
- [ ] Con la VPN attiva, navigazione e app di messaggistica funzionano senza differenze percepibili.
- [ ] ≥ 99% dei flussi TCP/UDP ha un UID ≠ -1 (escluso il DNS).
- [ ] ≥ 95% dei flussi TLS ha un dominio (SNI o DNS) in una sessione di navigazione tipica.
- [ ] I flussi QUIC di Vanadium mostrano l'SNI.
- [ ] Il crash simulato del motore porta alla chiusura della VPN e a una notifica.
