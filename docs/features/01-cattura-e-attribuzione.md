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
- **M0 (solo forwarding, piano in `docs/plans/M0.md`)**: nessun `addDnsServer`: le query DNS **non** attraversano il TUN e il motore non le vede (ADR-034, che corregge ADR-013; vedi sotto); TCP "dial-first" con RST se l'upstream fallisce (ADR-012); UDP con un socket upstream per 5-tupla (ADR-019); l'app non si esclude dalla propria VPN (ADR-014); foreground service `systemExempted` (ADR-011); ICMP non inoltrato e nessuna risposta sintetica agli echo; multicast e broadcast scartati (`nonUnicastDropped`). Dettagli dell'implementazione in ADR-027: timeout di inattività 2 h per TCP e 60 s per UDP (10 s sulla porta 53), al massimo 4096 associazioni UDP, errore fatale del TUN → `engine_error` e stop. Tutti i socket in uscita passano da `internal/upstream` e sono protetti prima di `connect()` (ADR-028).
- **M0, lato Android (P6)**: `HopVpnService` (`android/app/.../vpn/`). `TunConfig.m0` è una funzione pura (indirizzi `10.111.222.1/30` e `fd00:6877::1/126`, route `0.0.0.0/0` e `::/0`, MTU 1500, nessun DNS, `setMetered(false)`), applicata al `Builder` tramite l'interfaccia `TunBuilder`, che non ha né `setBlocking` né `addDisallowedApplication`. `EngineClient` (`:core:engine`) controlla `api.N` **prima** di aprire il TUN, così un fd staccato con `detachFd()` va sempre al motore; serializza `start`/`stop` con un mutex su `Dispatchers.IO`; `onEvents` accoda soltanto, e un `engine_error` fatale porta a `stop()` e allo stato `Failed` fuori dal thread Go. Il servizio poi chiude la VPN e mostra una notifica d'errore (se nel frattempo il consenso è stato revocato, nessuna notifica: la VPN risulta solo spenta). Stato condiviso servizio ↔ UI in `VpnStateHolder` (`Off`, `Starting`, `On(alwaysOn, lockdown)`, `Stopping`, `Error(reason)`). Cambio di rete: `NetworkMonitor` (`registerBestMatchingNetworkCallback` da API 31, `registerNetworkCallback` con priorità ethernet > Wi-Fi > cellulare su API 29–30) → `OnNetworkChanged()` solo quando cambia la rete sottostante usata, con debounce di 1 s.
- **DNS in M0, osservato in P6 sugli emulatori API 29 e 37**: senza `addDnsServer` le query **non** attraversano il TUN. Dopo la navigazione `udpOpened` resta 0 e non compaiono flussi verso la porta 53 o la 853: `netd` risolve direttamente sulla rete sottostante con i suoi DNS. Funziona, ma il motore non vede il DNS, e con l'upstream WireGuard (M5) il DNS uscirebbe fuori dal tunnel. L'intercettazione di M1 richiede quindi `addDnsServer` (DNS fittizio). **Confermato sul Pixel in P7** (`docs/plans/M0-P7.md`, punto 13) con Private DNS automatico, disattivato e "nome host". La UI lo dice tra i limiti ("Cosa HopWatch non vede") e nel testo dello stato.
- **Android 17 (targetSdk 37) e rete locale**: con la "local network protection" i socket upstream del motore, che appartengono all'UID di HopWatch, non raggiungono gli indirizzi della LAN senza il permesso di runtime `ACCESS_LOCAL_NETWORK` (gruppo "Dispositivi nelle vicinanze"). Senza, con la VPN attiva **nessuna** app raggiunge router, stampanti o TV. HopWatch lo chiede insieme a `POST_NOTIFICATIONS` all'avvio; se negato la VPN parte comunque e la Home lo spiega (ADR-033).
- **Permesso Rete di GrapheneOS** (ADR-037): `checkSelfPermission(INTERNET)` non vede la revoca; la Home e il servizio usano anche un socket di prova (`NetworkAccess`, creato e chiuso senza connetterlo). Se il servizio viene avviato dal sistema (always-on) e rinuncia prima del motore, mostra una notifica d'errore.
- **Always-on e blocco** (ADR-038): riletti dal servizio quando la Home torna in primo piano (`ACTION_REFRESH`) e prima di ogni stop; con always-on lo stop chiesto dall'app viene ignorato, perché il sistema non riavvierebbe la VPN.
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
