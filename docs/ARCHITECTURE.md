# Architettura

## Vista d'insieme

```
            App Android (profilo utente N)
 ┌──────────────────────────────────────────────────────────────┐
 │  Kotlin / Compose                                            │
 │  ┌────────────┐  ┌─────────────┐  ┌──────────────────────┐   │
 │  │ UI feature │←─│ ViewModel   │←─│ Repository (Room)    │   │
 │  │ map/conn/  │  │ StateFlow   │  │ flows, dns, geo,     │   │
 │  │ insights   │  └─────────────┘  │ hops, alerts, ...    │   │
 │  └────────────┘                   └──────────▲───────────┘   │
 │                                              │ batch insert  │
 │  ┌──────────────────────────┐      ┌─────────┴──────────┐    │
 │  │ HopVpnService            │      │ EventIngestor      │    │
 │  │ - Builder / TUN fd       │      │ decode + enrich    │    │
 │  │ - Controller impl:       │      │ (uid→pkg, screen,  │    │
 │  │   protect(), ownerUid()  │      │  foreground app)   │    │
 │  └──────┬───────────▲───────┘      └─────────▲──────────┘    │
 │         │ fd, cfg   │ callbacks             │ OnEvents([]byte)
 │ ════════╪═══════════╪═══════════ gomobile ══╪═══════════════ │
 │  ┌──────▼───────────┴───────────────────────┴─────────────┐  │
 │  │ Go engine (engine.aar)                                 │  │
 │  │  tun(fdbased) → gVisor netstack → TCP/UDP forwarders    │  │
 │  │        │                │                               │  │
 │  │   dns intercept   sniff(SNI/QUIC/STUN)   flow tracker   │  │
 │  │        │                │                     │         │  │
 │  │        └──────► upstream Dialer ◄─────────────┘         │  │
 │  │                 ├─ Direct (protected sockets)           │  │
 │  │                 └─ WireGuard (wireguard-go netstack)    │  │
 │  │   geo (MMDB) · probe (RTT, traceroute) · pcap           │  │
 │  └────────────────────────────────────────────────────────┘  │
 └──────────────────────────────────────────────────────────────┘
                     │ rete fisica (Wi-Fi / mobile)
```

## Flusso di un pacchetto
1. Un'app scrive su un socket → il kernel instrada nel **TUN** della VPN.
2. Il motore legge il fd e gVisor netstack riceve il SYN dell'app.
3. Il **forwarder** apre **prima** l'upstream (`Dialer.Dial`, socket protetto) misurando il tempo di connect, cioè l'**RTT passivo**; solo se il connect riesce completa l'handshake lato app (`CreateEndpoint`), altrimenti risponde con RST ("dial-first", ADR-012). Chiede l'**UID** via `Controller.OwnerUID(proto, src, dst)` (da M1).
4. Due goroutine copiano i dati app↔upstream. Sui primi byte del client `sniff` estrae l'SNI (TLS) senza bloccare la copia.
5. UDP: per ogni associazione 5-tupla si crea un socket upstream. Sul primo pacchetto verso la 443 si prova il parse QUIC Initial; STUN viene riconosciuto e marcato.
6. DNS (verso l'IP fittizio `10.111.222.2:53`, da M1, ADR-039) viene parsato e inoltrato: di default in **DNS over TLS** verso il resolver scelto (Quad9 di default, Cloudflare o personalizzato; certificato verificato, nessun fallback in chiaro salvo scelta dell'utente, ADR-051), oppure in chiaro ai DNS della rete sottostante se l'utente lo sceglie. Le risposte popolano la cache IP→nome; TCP/853 verso l'IP fittizio riceve un RST (il DoT opportunistico di `netd` ripiega su UDP/53). In M0 la VPN non imposta server DNS e le query non attraversano il TUN (ADR-034).
7. Il **flow tracker** aggiorna i contatori ed emette eventi `flow_open`, `flow_update` (periodico) e `flow_close` in un buffer. Ogni ~500 ms il buffer viene serializzato e passato a Kotlin con `EventSink.OnEvents`.
8. Kotlin arricchisce gli eventi (UID → package/label/profilo, schermo, app in primo piano, versione dell'app) e li scrive in Room a batch.
9. I lookup geo (MMDB) avvengono nel motore: l'evento `flow_open` contiene già paese, ASN, organizzazione, coordinate e precisione.
10. Gli analizzatori (`traffic-intel`) girano su Kotlin a eventi (nuovo flusso) e periodicamente (WorkManager) e scrivono `alerts`.

## Componenti Go (`engine/internal`)
Vedi `.claude/agents/go-engine.md` per le responsabilità di dettaglio. I punti chiave:
- **Un solo stack gVisor** per istanza, NIC con promiscuous + spoofing.
- **Dialer** intercambiabile a runtime (diretto ↔ WireGuard) senza riavviare la VPN; le connessioni esistenti restano sul dialer con cui sono nate.
- **Sonde** in un worker pool limitato (max 2 traceroute contemporanei, rate limit globale).

## Componenti Kotlin (`android/`)
- `app`: Activity, navigazione, `HopVpnService`, notifiche, `BootReceiver` (riavvio se "VPN sempre attiva" non è configurata), DI.
- `core/engine`: wrapper sicuro dell'aar (`EngineClient`), decodifica degli eventi, mapping dei modelli.
- `core/data`: Room, DAO, repository, retention, export/import dello snapshot.
- `core/model`: data class di dominio.
- `feature/*`: UI e ViewModel per area.
- `build-logic/` (da M1): included build con le convention plugin `hopwatch.android.{application,library,compose,room}` (ADR-058).

## Concorrenza e prestazioni
- Go: una goroutine per direzione per flusso TCP e per associazione UDP (in M0 un socket upstream per 5-tupla, ADR-019); i pacchetti del TUN si elaborano sulla goroutine che legge il fd (`fdbased` con un solo processore, ADR-027). Pool di buffer (`sync.Pool`, 64 KB). Inattività: un unico sweeper per TCP, una deadline riarmata a ogni scadenza per UDP; nessun ticker a riposo.
- Unico punto di dial: solo `internal/upstream` crea socket in uscita, ciascuno protetto con `Protect` prima di `connect()`, e un test statico lo verifica (ADR-028).
- JNI: solo batch. Target ≤ 2 chiamate al secondo in steady state.
- Room: un writer (`Dispatchers.IO.limitedParallelism(1)`), inserimenti in transazione.
- UI: Paging 3 per le liste, mappa aggiornata al massimo 1 volta al secondo in modalità live.

## Ciclo di vita
- `startVpn` → `VpnService.prepare` (consenso) → `Builder.establish()` → `Engine.Start(fd, configJSON, controller, sink)`.
- Cambio di rete → `Engine.OnNetworkChanged()`: chiusura dei socket upstream legati alla rete precedente, nuovo handshake WireGuard.
- `onRevoke` / stop → `Engine.Stop()` (flush degli eventi pendenti) → chiusura del fd.
- Crash del motore → recover in Go → evento `engine_error` → Kotlin ferma la VPN e notifica l'utente.

## Profili utente
Ogni profilo Android ha la sua istanza dell'app, la sua VPN e il suo DB. Il confronto tra profili avviene solo tramite export/import manuale degli snapshot (scheda 11).

## Sicurezza dell'app stessa
- DB in storage interno (protetto dalla cifratura file-based di Android e dal sandbox delle app); `allowBackup=false`.
- Nessun componente esportato tranne l'Activity di avvio, il `VpnService` (con `BIND_VPN_SERVICE`) e il tile Quick Settings.
- Le chiavi WireGuard sono salvate con Android Keystore (cifratura del file di config).
