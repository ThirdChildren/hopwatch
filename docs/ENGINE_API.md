# API del motore (gomobile)

Il package Go `engine/mobile` (nome gomobile `mobile`; con `-javapkg dev.hopwatch.engine` la classe Java è `dev.hopwatch.engine.mobile.Mobile`) è l'**unico** punto di contatto tra Kotlin e Go. Contiene solo glue: valida l'input, converte e delega a `internal/`.

> Il contratto va riportato anche nei doc comment, in inglese, di `engine/mobile`, così resta leggibile accanto al codice.

Vincoli gomobile: tipi ammessi `string`, `[]byte`, `bool`, `int`, `int32`, `int64`, `float64`, `error`, struct esportate con campi di quei tipi e interfacce con metodi di quei tipi. **Niente slice di struct, niente map.** Per i dati strutturati si usano payload `[]byte` o stringhe JSON (ADR-010, confermata da ADR-040).

**Livello corrente: `api.2`** (M1, dal passo P3 di `docs/plans/M1.md`; ADR-040). `api.1` era il livello di M0 (`v0.1.0`): le differenze sono in fondo, §"Da `api.1` ad `api.2`". Dal merge di P3 il motore nel repository è `api.2`; da P6 `LoadGeoDB` e `LookupGeo` sono implementate (ADR-043, ADR-070), il DNS fittizio arriva con P5a e le chiavi `dnsUpstream`, `dotServer`, `dnsFallback` con P5c (implementate, ADR-079).

## Interfacce implementate da Kotlin

```go
// Controller is implemented by the Android VpnService.
type Controller interface {
    // Protect excludes the socket from the VPN (VpnService.protect). Must be
    // called before connect(). Returns false if protection failed.
    Protect(fd int32) bool
    // OwnerUID resolves the app owning a connection (ConnectivityManager.
    // getConnectionOwnerUid). proto: 6=TCP, 17=UDP. src is the app side of
    // the connection as seen in the TUN, dst the original destination.
    // Returns -1 if unknown. Since api.2 the engine calls it once per flow,
    // never on the packet path (ADR-041).
    OwnerUID(proto int32, srcIP string, srcPort int32, dstIP string, dstPort int32) int32
}

// EventSink receives batched events. payload is a JSON array (see below).
// Since api.2 OnEvents may block (backpressure): the engine calls it from a
// single dedicated goroutine, never from the packet path (ADR-040).
type EventSink interface {
    OnEvents(payload []byte)
}
```

## Funzioni esportate in `api.2`

```go
func Start(tunFd int32, configJSON string, c Controller, s EventSink) error
func Stop() error
func IsRunning() bool
func OnNetworkChanged() error
func UpdateConfig(configJSON string) error              // dnsServers, dnsUpstream, dotServer, dnsFallback, flowUpdateIntervalMs
func LoadGeoDB(kind string, path string) (string, error) // kind "country"|"asn"; ritorna i metadati JSON
func LookupGeo(ipsJSON string) string                    // array JSON di IP (max 4096) -> array JSON di geo
func Stats() string                                       // JSON, vedi sotto
func Version() string                                     // "engine/0.2.0+api.2"
```

Previste nelle milestone successive (aggiunte compatibili, salvo diversa ADR): `LoadGeoDB` con `kind` `city` (M2) e `ixp` (M3); `Trace(dstIP string, optsJSON string) (int64, error)` e `CancelTrace(traceID int64)` con gli eventi `trace_*` (M3); evento `stun` (M4); `SetUpstreamWireGuard(wgConfig string) error` (M5); `StartPcap(path string, snaplen int32) error` e `StopPcap() error` (M8).

## Semantica

### Ciclo di vita (invariato da `api.1`)
- **Proprietà del fd**: `Start` diventa proprietario di `tunFd` (Kotlin usa `ParcelFileDescriptor.detachFd()`) e lo chiude **sempre**, anche quando ritorna errore. Kotlin non lo chiude mai.
- **Modalità del fd**: il fd può essere bloccante o non bloccante. Il motore lo mette in `O_NONBLOCK` da solo (`fdbased.New` di gVisor) e lo legge con `ppoll` più un eventfd di stop, quindi Kotlin **non** chiama `Builder.setBlocking` (verificato in P5, `docs/plans/M0.md` §5).
- `Start` non blocca: prepara lo stack, avvia le goroutine e ritorna. Errore se il motore è già attivo o la config non è valida.
- `Stop` è idempotente e blocca finché tutte le goroutine sono terminate (massimo 3 s); chiude i socket upstream e il fd. Non va chiamato dal thread di una callback.
- `Protect` viene chiamato prima di `connect()` su thread Go; se ritorna `false` la connessione viene abortita (RST all'app) e conta in `protectErrors`.
- `OnNetworkChanged` chiude tutte le connessioni upstream (RST verso le app TCP, chiusura delle associazioni UDP, chiusura delle connessioni DoT); i flussi chiusi così hanno `reason: "network_change"`.
- Kotlin chiama `Start`, `Stop`, `Stats`, `UpdateConfig`, `LoadGeoDB` e `LookupGeo` da `Dispatchers.IO`, mai dal main thread.
- A motore fermo: `Stop` ritorna `nil`, `IsRunning` `false`, `OnNetworkChanged` e `UpdateConfig` sono no-op che ritornano `nil`, `Stats` restituisce lo schema completo con tutti i contatori a zero (`geo` riflette comunque i DB caricati).
- `Start` ritorna errore anche con `tunFd < 0` (nulla da chiudere) e con `Controller` o `EventSink` nil (con `tunFd` valido lo chiude comunque). Lato Java ogni `error` diventa un'eccezione (`throws Exception`).
- **Errore del TUN** (lettura fallita, oppure 3 scritture consecutive fallite con errori non transitori): il motore emette subito `engine_error` con `fatal: true` e si ferma da solo, chiudendo anche il fd. `IsRunning` diventa `false` e `Stats` torna a zero. Kotlin ferma la VPN e chiama comunque `Stop` (idempotente), da `Dispatchers.IO` e mai dentro `OnEvents`. Un nuovo `Start` dopo un arresto fatale è ammesso. La causa della chiusura del TUN si registra a `info` anche durante uno stop (ADR-047): `msg="tun read loop ended" code=tun_read cause=none|eof|io|badfd|other errno=<EIO|EBADFD|…|none> stopping=<bool>`. La classe viene dal fd a ciclo finito (ADR-056), perché l'errore di gVisor non distingue `EIO`, `EBADFD`, fine file e stop.
- `Protect` rifiutato: ogni socket conta in `protectErrors`, ma si emette un solo `engine_error{code:"protect", fatal:false}` per esecuzione.
- Forwarding: TCP dial-first, UDP per 5-tupla, ICMP non inoltrato, multicast e broadcast scartati (ADR-012, ADR-019, ADR-027). Tutti i socket in uscita, DNS e DoT compresi, passano da `internal/upstream` (ADR-028, guardia ADR-047).

### Novità di `api.2`
- **`OwnerUID`** (ADR-041): TCP, in una goroutine avviata insieme al dial upstream e attesa prima di `CreateEndpoint` o del RST (il socket dell'app esiste ancora, in `SYN_SENT`); UDP, nella goroutine dell'associazione prima del dial. Un risultato per flusso, salvato nel record e riportato in `flow_open`; anche i dial falliti hanno un UID. Chiamato anche sul 5-tupla delle query al DNS fittizio (`dns.uid`). `-1` conta in `uidUnknown`. L'attesa dopo il dial è limitata a 2 s: oltre, il flusso prosegue con UID -1 (ADR-064). Un'eccezione o un panic nella callback valgono -1 (con `engine_error{code:"panic",fatal:false}`).
- **`OnEvents`**: un solo chiamante, al massimo 1000 eventi per payload (≈ 250 KB). Kotlin può bloccare se è indietro: il motore continua a inoltrare e accoda (limiti in §"Eventi"). Durante `Stop` il motore emette `flow_close` (`reason: "stop"`) per i flussi attivi e consegna l'ultimo payload prima di ritornare: **Kotlin non deve tenere bloccato il consumo mentre chiama `Stop`** (in `EngineClient` il consumatore non prende il mutex di `start`/`stop`). In Kotlin (`EngineClient`, ADR-040, ADR-068): canale di 16 payload; se è pieno `OnEvents` blocca il thread Go finché il consumatore non drena. Ogni payload porta il `runId` della sua `Start`; quando `Stop` ritorna (anche con `ErrStopTimeout`) la run è chiusa, il consumatore riceve `runEnded(runId)` dopo tutti i suoi eventi e i payload tardivi di quella run vengono scartati, anche dopo un nuovo `Start`.
- **`UpdateConfig`**: accetta solo `dnsServers`, `dnsUpstream`, `dotServer`, `dnsFallback` e `flowUpdateIntervalMs` (le altre chiavi sono ignorate, una chiave assente lascia il valore corrente, anche se vale `null`); stesse regole di validazione di `Start`; valore non valido → errore e config invariata. Un cambio di `dnsUpstream` o `dotServer` chiude le connessioni DoT aperte. Kotlin lo chiama a ogni cambio della rete sottostante (nuovi `dnsServers`) **prima** di `OnNetworkChanged`, e a ogni cambio delle impostazioni DNS.
- **`LoadGeoDB`** (ADR-043): registro di **processo**, indipendente da `Start`/`Stop` (i DB restano caricati tra una sessione VPN e l'altra). `path` è un `.mmdb` non compresso; il file viene mappato in memoria e **non** va cancellato né riscritto finché è caricato: Kotlin scrive una versione nuova con un nome nuovo, chiama `LoadGeoDB`, poi cancella la vecchia. `path` vuoto scarica il DB. Verifica `database_type` (contiene `Country` o `ASN`, coerente con `kind`) e ritorna `{"kind":"country","type":"DBIP-Country-Lite","buildEpoch":1764547200,"ipVersion":6}` (`type` al massimo 128 caratteri ASCII stampabili); con `path` vuoto ritorna `{"kind":"<kind>"}`. Kind diversi da `country`/`asn` → errore. Sostituzione atomica: i lookup in corso finiscono sul lettore vecchio, che si chiude con l'ultimo. Un errore (anche un fault durante il caricamento) lascia caricato il DB precedente; un file troncato o riscritto mentre è caricato non fa cadere il processo: il DB viene disattivato (log a `warn`, `Stats.geo` false) finché non se ne carica uno nuovo.
- **`LookupGeo`**: per lo snapshot, quando un flusso non ha geo (DB caricato dopo); non serve per i flussi normali. Input: array JSON di stringhe IP, al massimo 4096. Output: `[{"ip":"<input invariato>","cc":"XA","asn":4200000001,"org":"…","acc":"country"},{"ip":"10.0.0.1","acc":"none"}]`, campi assenti se sconosciuti; `acc` come in `flow_open.geo`; senza DB un IP pubblico ha solo `ip`; le stringhe che non sono IP si saltano (allineare su `ip`, non sull'indice); `[]` per JSON non valido, per più di 4096 elementi o per più di 512 KiB. Non richiede il motore avviato.
- **DNS fittizio** (ADR-039): con `fakeDns` impostato, UDP/53 e TCP/53 verso quell'IP vanno al relay interno; TCP/853 verso `fakeDns` → RST immediato (il DoT opportunistico di `netd` ripiega su UDP/53); ogni altra porta verso `fakeDns` → RST (TCP) o scarto (UDP). Le query al DNS fittizio non sono flussi (niente `flow_*`): producono eventi `dns`. Il motore non fa mai un dial verso `fakeDns`.
- **Inoltro del DNS** (ADR-039, ADR-051): con `dnsUpstream: "network"` ogni query va invariata ai `dnsServers` con un socket protetto per query (UDP per le query arrivate su UDP, TCP per quelle su TCP, una connessione per query), timeout 2 s per server (connessione compresa), poi il successivo; si parte dall'ultimo server che ha risposto (un nuovo `dnsServers` riparte dal primo). Si accetta solo una risposta con lo stesso ID e il bit QR. Una query interrotta da `OnNetworkChanged` viene inoltrata una volta ancora ai server nuovi; con `Stop` le query in volo restano senza risposta. Al massimo 64 query in volo (oltre: SERVFAIL immediato) e 8 per connessione TCP (pipelining, risposte anche fuori ordine); al massimo 64 connessioni TCP contemporanee verso `fakeDns:53` (oltre: RST). Datagrammi più corti di 12 byte o con QR=1 si scartano senza risposta; su TCP un messaggio che non è una query chiude la connessione. Il SERVFAIL del motore ha ID, opcode e RD della query, RA, la prima domanda e nessun OPT. Le sessioni verso `fakeDns` non sono chiuse da `OnNetworkChanged` (sono locali al TUN): inattività 10 s. Dalle risposte inoltrate il motore raccoglie i `public_name` ECH dei record `HTTPS`/`SVCB` (ADR-072). **SERVFAIL, NOTIMP o REFUSED** di un server (finding 32): si prova il server successivo, fino all'ultimo; se tutti rispondono così torna l'ultima risposta (`origin: "resolver"`) e il server preferito non cambia; NXDOMAIN è definitivo. Nessun server utilizzabile → SERVFAIL.
- **DNS over TLS** (ADR-051, ADR-079), con `dnsUpstream: "dot"`: le query (UDP e TCP) vanno in DoT (RFC 7858, porta 853) agli indirizzi di `dotServer`.
  - **Connessione e verifica**: socket TCP protetti di `upstream.Dialer`, poi `tls.Client` (mai `tls.Dial`), TLS ≥ 1.2, certificato verificato su `dotServer.name` e sulle radici di sistema di Android: quelle di `/apex/com.android.conscrypt/cacerts` se la cartella fornisce almeno un certificato, altrimenti di `/system/etc/security/cacerts` (mai unite, come fa Android), meno le CA di sistema disattivate dall'utente (`/data/misc/user/<n>/cacerts-removed`, se leggibile); mai le CA aggiunte dall'utente; nessun pinning; caricate una volta per processo. Senza radici leggibili ogni query fallisce con `tls_verify` senza aprire socket. Nessun modo di saltare la verifica né di riprendere una sessione TLS: ogni handshake è completo, così il resolver non può collegare le reti del telefono (`InsecureSkipVerify`, `VerifyPeerCertificate`, `VerifyConnection` e `ClientSessionCache` vietati da un test in tutto il motore).
  - **Connessioni e query**: una connessione per indirizzo, con più query in volo (ID del motore rimappato sulla risposta, risposte anche fuori ordine). Chiusa dopo 30 s senza query (nessun keepalive, timer o goroutine a riposo), a ogni `OnNetworkChanged` (che interrompe anche le connessioni in apertura) e a ogni cambio di `dnsUpstream` o `dotServer`. Una query in volo durante un cambio di `dotServer` passa al nuovo resolver.
  - **Tempi**: 4 s per l'intera query; 5 s per connessione e handshake, che proseguono anche se la query che li ha avviati rinuncia; 3 s per query e indirizzo. Si parte dall'ultimo indirizzo che ha risposto; il successivo parte dopo un errore, oppure dopo 1 s se nessun tentativo ha ancora inviato la query. Una connessione chiusa dal server mentre la query partiva fa ripetere la query una volta sullo stesso indirizzo.
  - **Finestra dopo un fallimento**: dopo un fallimento su tutti gli indirizzi, per 20 s le query falliscono subito senza aprire socket (SERVFAIL, o fallback con `"network"`); poi una sola query alla volta riprova il DoT. Una connessione stabilita (certificato verificato) e `OnNetworkChanged` chiudono la finestra; una query scaduta per il limite di 4 s mentre una connessione è in apertura conta come fallimento solo se anche quella fallisce.
  - **Padding e dimensione**: padding EDNS(0) a blocchi di 128 byte (RFC 8467) solo se la query ha già un record OPT, che deve essere l'ultimo, senza TSIG; un padding già presente viene sostituito. La risposta torna così com'è salvo l'ID, con un'eccezione: una query arrivata su UDP la cui risposta DoT supera il suo limite UDP (512 byte senza OPT, altrimenti la dimensione dell'OPT, minimo 512) riceve una risposta troncata (TC, la sola domanda) e `netd` riprova su TCP/53.
  - **Fallimenti e fallback**: con `dnsFallback: "none"` un fallimento DoT dà un SERVFAIL del motore con lo stesso ID, mai un inoltro in chiaro; con `"network"` la query va in chiaro ai `dnsServers` (`dns.upstream: "fallback"`, `dnsFallbacks` +1). Nessun fallback per una risposta del resolver (SERVFAIL compreso), per una query interrotta da `OnNetworkChanged` o da `Stop`, né per un cambio di `dotServer`. Una query in volo quando `dnsUpstream` passa a `network` va ai `dnsServers` come modalità corrente.
  - **Rcode d'errore** (finding 32): SERVFAIL, NOTIMP o REFUSED del resolver fanno provare al massimo un indirizzo in più (gli indirizzi di un resolver DoT sono lo stesso servizio anycast), poi torna l'ultima risposta.
  - Le connessioni DoT del motore non sono flussi.
- **Osservazione passiva** (ADR-039 punto 4): le risposte sui flussi UDP/53 di un'app verso altri server alimentano la cache IP→nome e producono eventi `dns` con `via: "passive"` e `flowId`.
- **Cache IP→nome** (ADR-039 punto 5): per ogni IP il nome chiesto dall'app (non il CNAME finale), scadenza max(TTL, 60 s) + 1 h, LRU a 16 384 voci. Fornisce `dnsName` (sempre, ADR-075) e `domain` (`domainSrc: "dns"`) a `flow_open` quando non c'è un nome migliore.
- **Nome del flusso** (ADR-042): SNI e primo ALPN dal ClientHello TLS letti senza bloccare (accumulatore fino a 16 KiB), presenza di ECH; sulla porta 80 solo l'intestazione `Host` (niente metodo né path). Il nome arriva con un `flow_update`, non ritarda `flow_open`. Con ECH il nome esterno va sempre in `sniOuter`; se non è un fronte ECH noto diventa `domain` con `domainSrc: "sni_outer"` e la precedenza sul DNS, se è un fronte noto va in `echFront` e `domain` resta quello del DNS (ADR-066, ADR-075). Fronti noti: tabella curata nel motore (`internal/dns/echfronts.json`), `public_name` imparati nella run dai record `HTTPS`/`SVCB` (ADR-072) e quelli delle run precedenti passati da Kotlin con `echFronts`. SNI del QUIC in M2.
- **Geo** (ADR-043, ADR-070): `flow_open.geo` con paese e ASN se i DB sono caricati; `geo` assente = nessun DB caricato e destinazione pubblica (`LookupGeo` la completa dopo). Nessun lookup per indirizzi privati o speciali (RFC 1918, CGNAT, link-local, ULA, loopback, multicast, documentazione; elenco completo in ADR-070): `{"acc":"none"}` sempre, anche senza DB. `64:ff9b::/96`: la geo è quella dell'IPv4 incorporato. Anche i `flow_open` dei dial falliti hanno la geo. I DB si caricano uno per tipo: un flusso aperto tra i due `LoadGeoDB` può avere solo `cc` o solo `asn`.
- Il motore **non** conosce package, label, profilo, schermo o app in primo piano: li aggiunge Kotlin. Nessun IP, porta, dominio o nome di app (né il nome o l'IP del resolver DoT) nei `msg` di `engine_error` né nei log a `warn` e superiori.

## Config (`configJSON`) in `api.2`

| Chiave | Default | Valori ammessi | In `UpdateConfig` |
|---|---|---|---|
| `mtu` | 1500 | intero in [1280, 9000] | no |
| `logLevel` | `warn` | `debug`, `info`, `warn`, `error` (maiuscole/minuscole indifferenti); Kotlin manda `warn` nelle build non `debuggable`, `info` in quelle di debug (ADR-047) | no |
| `batchIntervalMs` | 500 | intero in [50, 10000] | no |
| `fakeDns` | `""` (intercettazione spenta) | letterale IPv4 unicast (non loopback, link-local, multicast, broadcast né IPv4-mapped); Kotlin manda `10.111.222.2` solo se ha chiamato `addDnsServer` con lo stesso indirizzo | no |
| `dnsServers` | `[]` | fino a 8 letterali IP (IPv6 con `%zona` facoltativa), porta 53 implicita; indirizzi unicast, zona al massimo di 64 caratteri e solo su un indirizzo specifico (`::%x` è rifiutato); usati con `dnsUpstream: "network"` e per il fallback. Con `fakeDns` impostato non sono ammessi `fakeDns`, gli altri indirizzi della sua /30, indirizzi loopback o non specificati (anche IPv4-mapped): errore senza riportare il valore. Se il DNS della rete reale cade in quella sottorete, Kotlin sceglie un altro `fakeDns` (e sottorete del TUN). I nuovi valori di `UpdateConfig` valgono dalla query successiva | sì |
| `dnsUpstream` | `network` | `network` (in chiaro ai `dnsServers`) o `dot` (ADR-051); Kotlin manda `dot` di default | sì |
| `dotServer` | `null` | `{"name": nome host di 1–253 caratteri (etichette di lettere, cifre e trattini da 1 a 63, niente punto finale, niente IP letterale; maiuscole ammesse, salvato in minuscolo), "addrs": 1–4 letterali IP}`, porta 853 implicita; obbligatorio con `dnsUpstream: "dot"`, ammesso (e inutilizzato) con `network`. Gli indirizzi seguono le regole di `dnsServers` (con `fakeDns`: mai `fakeDns`, la sua /30, loopback o non specificati, anche IPv4-mapped) e non sono mai loopback, anche senza `fakeDns`; errore senza riportare il valore; `null` in `UpdateConfig` lascia il valore corrente | sì |
| `dnsFallback` | `none` | `none` (errore DoT → SERVFAIL) o `network` (la query fallita in DoT va in chiaro ai `dnsServers`) | sì |
| `flowUpdateIntervalMs` | 5000 | intero in [1000, 60000] | sì |
| `echFronts` | `[]` | `public_name` ECH imparati nelle run precedenti (ADR-075): fino a 1024 voci (oltre → `ErrInvalidConfig`, anche se alcune non sono valide; l'errore non riporta i nomi); nomi DNS con le regole di ADR-067, presi in minuscolo e senza punto finale, duplicati una sola volta; nomi non validi ignorati senza errore; fronti ECH noti per tutta la run, senza scadenza né espulsione, anche con il DNS fittizio spento (mai fusi nell'insieme LRU della run); Kotlin manda i più recenti per `lastSeen`, al massimo 32 KiB di JSON | no |

Stringa vuota, `{}` e `null` equivalgono alla configurazione di default; una chiave assente o `null` prende il default. Le chiavi sconosciute vengono ignorate. Un valore fuori intervallo, di tipo sbagliato o un JSON malformato fanno fallire `Start` (o `UpdateConfig`). Dimensione massima di `configJSON`: 64 KiB. I messaggi d'errore non riportano i valori ricevuti.

```json
{ "mtu": 1500, "logLevel": "warn", "batchIntervalMs": 500,
  "fakeDns": "10.111.222.2", "dnsServers": ["192.0.2.1", "fe80::1%wlan0"],
  "dnsUpstream": "dot", "dnsFallback": "none",
  "dotServer": {"name": "dns.quad9.net", "addrs": ["9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9"]},
  "flowUpdateIntervalMs": 5000, "echFronts": ["ech-front.example.net"] }
```

Preset di Kotlin per `dotServer` (ADR-051, verificati il 2026-11-29): Quad9 `dns.quad9.net` (9.9.9.9, 149.112.112.112, 2620:fe::fe, 2620:fe::9, default; filtra i domini malevoli rispondendo `NXDOMAIN`), Quad9 senza filtro `dns10.quad9.net` (9.9.9.10, 149.112.112.10, 2620:fe::10, 2620:fe::fe:10) e Cloudflare `one.one.one.one` (1.1.1.1, 1.0.0.1, 2606:4700:4700::1111, 2606:4700:4700::1001). Chiavi previste più avanti: `probes` (M2/M3), WireGuard con la sua funzione (M5).

## `Stats()` in `api.2`

```json
{ "uptimeMs": 120000, "tcpActive": 12, "udpActive": 3, "tcpOpened": 456, "udpOpened": 78,
  "bytesUp": 1048576, "bytesDown": 8388608, "dialErrors": 4, "protectErrors": 0,
  "udpDropped": 0, "nonUnicastDropped": 2,
  "dialErrorsV4": 0, "dialErrorsV6": 4,
  "dialErrorsBy": {"refused": 0, "timeout": 0, "unreachable": 4, "permission": 0, "other": 0},
  "networkChanges": 1, "goroutines": 57, "goHeapBytes": 7340032,
  "flowsOpened": 534, "uidUnknown": 2, "eventsDropped": 0,
  "dnsQueries": 310, "dnsFailures": 1, "dnsCacheEntries": 288,
  "dnsRejected": 2, "echPublicNames": 12, "udpFailedDropped": 19, "udpNegEntries": 1,
  "dnsOverload": 0, "dnsMalformed": 0, "dnsPassive": 3,
  "dotState": "ok", "dotQueries": 305, "dotFailures": 0, "dotHandshakes": 4, "dnsFallbacks": 0,
  "geo": {"country": true, "asn": true} }
```
Significato dei campi (solo aggiunte rispetto ad `api.1`; nessun campo rimosso):
- `tcpActive`/`udpActive` sono i flussi aperti in questo momento; `tcpOpened`/`udpOpened` quelli aperti dall'avvio con l'upstream connesso (un dial fallito non conta; le query al DNS fittizio non contano).
- `bytesUp`/`bytesDown` contano i byte di payload app → upstream e upstream → app, senza gli header.
- `dialErrors` conta i dial upstream falliti per un motivo diverso dalla protezione, compresi quelli del relay del DNS fittizio e i ritentativi UDP falliti (che non producono eventi): può superare il numero di `flow_close(dial_failed)`; `protectErrors` i socket che la piattaforma non ha protetto (nessun `connect()` eseguito), anche quelli del relay DNS.
- `udpDropped`: pacchetti delle nuove associazioni UDP rifiutate perché si è raggiunto il limite di 4096. `nonUnicastDropped`: pacchetti verso multicast, broadcast o indirizzi non specificati.
- `dialErrorsV4`/`dialErrorsV6`: dial falliti per versione IP dei pacchetti dell'app (un IPv4-mapped in IPv6 conta come IPv6); sommano a `dialErrors`. `dialErrorsBy`: `refused` (`ECONNREFUSED`), `timeout` (`ETIMEDOUT`, scadenza del dial o del socket, anche `context.DeadlineExceeded`), `unreachable` (`ENETUNREACH`, `EHOSTUNREACH`), `permission` (`EPERM`, `EACCES`: permesso Rete di GrapheneOS o `ACCESS_LOCAL_NETWORK`), `other` (anche le cancellazioni per cambio di rete o stop); le classi sommano a `dialErrors`. Gli errori di protect restano solo in `protectErrors`.
- `networkChanges`: chiamate a `OnNetworkChanged` effettive (a motore avviato). `goroutines` (`/sched/goroutines:goroutines`) e `goHeapBytes` (`/memory/classes/heap/objects:bytes`, l'equivalente di `HeapAlloc`) da `runtime/metrics`, che non ferma il mondo (`ReadMemStats` sì); descrivono il processo intero. A motore fermo valgono 0 come gli altri contatori.
- `flowsOpened`: flussi con `flow_open` (anche i dial falliti); `uidUnknown`: flussi con UID -1; `eventsDropped`: eventi scartati perché la coda era piena (deve restare 0).
- `dnsQueries`: query ricevute dal DNS fittizio (UDP e TCP), comprese quelle a cui ha risposto il motore; `dnsFailures`: query a cui il motore ha risposto SERVFAIL da solo (nessun server configurato o raggiungibile, `Protect` rifiutato, oppure più di 64 query in volo); `dnsCacheEntries`: voci della cache IP→nome (al massimo 16 384). `dnsOverload`: query a cui il motore ha risposto SERVFAIL subito perché 64 erano già in volo (una parte di `dnsFailures`). `dnsMalformed`: scambi DNS senza una domanda interpretabile, ciascuno contato una volta: query al DNS fittizio (≥ 12 byte, QR=0; inoltrate lo stesso, il relay è trasparente) e risposte, inoltrate o osservate, che per questo non producono un evento `dns`. `dnsPassive`: risposte osservate sui flussi UDP/53 delle app verso altri server (un flusso con 8 risposte non DNS di fila non si osserva più). `dnsRejected`: connessioni TCP resettate e datagrammi UDP scartati verso `fakeDns` su porte diverse dalla 53 (853 compresa: utile per verificare il ripiego del DoT opportunistico di `netd`), più le connessioni TCP alla 53 oltre le 64 contemporanee (le sessioni TCP del DNS fittizio non contano nel limite delle associazioni UDP, quelle UDP sì). `echPublicNames`: `public_name` ECH imparati in questa run dalle risposte del DNS fittizio e da quelle passive (ADR-066, ADR-072; al massimo 1024, anche con il DNS fittizio spento); la tabella curata e `echFronts` non contano.
- `udpFailedDropped`: datagrammi UDP scartati senza un nuovo dial perché l'ultimo dial della loro 5-tupla è fallito e il ritentativo non è ancora dovuto (un solo `flow_close(dial_failed)` per 5-tupla; ritentativo con backoff da 1 s a 30 s; ADR-071). `udpNegEntries` (valore istantaneo): 5-tuple UDP in attesa del ritentativo (al massimo 1024; svuotate a ogni cambio di rete).
- `dotState`: `off` (`dnsUpstream: "network"` o DNS fittizio spento; anche a motore fermo), `idle` (nessuna connessione aperta e nessun fallimento dopo l'ultima risposta; anche all'avvio con `dot` e dopo un cambio di `dotServer`), `ok` (l'ultima query ha avuto risposta, o una connessione è stata stabilita dopo un fallimento), `failing` (l'ultima query è fallita su tutti gli indirizzi; resta tale, anche dopo `OnNetworkChanged`, fino alla prossima risposta o connessione stabilita; una query scaduta mentre una connessione era in apertura conta solo se anche questa fallisce). `dotQueries`: query inoltrate in DoT (non quelle rifiutate subito nei 20 s dopo un fallimento); `dotFailures`: query DoT fallite su tutti gli indirizzi (non le risposte d'errore del resolver né le query rifiutate nella finestra; contata quando fallisce l'ultima connessione in apertura, se la query è scaduta prima); `dotHandshakes`: handshake TLS completati, tutti completi (nessuna ripresa); `dnsFallbacks`: query passate in chiaro per il fallback, solo se c'era almeno un `dnsServers` (comprese quelle rifiutate nella finestra).
- `geo`: quali DB sono caricati nel registro di processo.

Arrivo dei campi durante M1: `dialErrorsV4`…`goHeapBytes` in P2 (aggiunta compatibile ad `api.1`); `flowsOpened`, `uidUnknown`, `eventsDropped` in P3; `dnsQueries`, `dnsFailures`, `dnsRejected`, `echPublicNames`, `udpFailedDropped`, `udpNegEntries` in P5a, `dnsCacheEntries`, `dnsOverload`, `dnsMalformed`, `dnsPassive` in P5b; `dot*` e `dnsFallbacks` in P5c; `geo` in P6.

## Eventi (`OnEvents` payload)

Array JSON di oggetti con un campo `t` (tipo). Tutti i timestamp sono in **ms epoch UTC**; durate e timeout nel motore usano il clock monotono.

```json
[
 {"t":"flow_open","id":1842,"ts":1764150000123,"proto":6,
  "src":"10.111.222.1:48211","dst":"203.0.113.53:443","uid":10234,
  "domain":"example.org","domainSrc":"dns","dnsName":"example.org",
  "geo":{"cc":"US","asn":64500,"org":"Example Org","acc":"country"}},
 {"t":"flow_update","id":1842,"ts":1764150001200,"up":517,"down":0,
  "domain":"www.example.org","domainSrc":"sni","alpn":"h2","ech":false},
 {"t":"flow_update","id":1844,"ts":1764150001300,"up":1800,"down":0,
  "domain":"news.example.net","domainSrc":"sni_outer","sniOuter":"news.example.net","alpn":"h2","ech":true},
 {"t":"flow_update","id":1845,"ts":1764150001400,"up":1800,"down":0,
  "echFront":"cloudflare-ech.com","sniOuter":"cloudflare-ech.com","alpn":"h2","ech":true},
 {"t":"flow_update","id":1842,"ts":1764150006200,"up":5120,"down":20480},
 {"t":"flow_close","id":1842,"ts":1764150030000,"up":6144,"down":40960,"reason":"fin"},
 {"t":"flow_open","id":1843,"ts":1764150031000,"proto":6,"src":"[fd00:6877::1]:40122","dst":"[2001:db8::1]:443","uid":10234,"domainSrc":"none"},
 {"t":"flow_close","id":1843,"ts":1764150031001,"up":0,"down":0,"reason":"dial_failed","err":"unreachable"},
 {"t":"dns","ts":1764150000001,"qname":"example.org","qtype":"A","rcode":0,
  "answers":["203.0.113.53"],"ttl":60,"uid":-1,"via":"fake","upstream":"dot","origin":"resolver","ms":12},
 {"t":"dns","ts":1764150000002,"qname":"example.org","qtype":"HTTPS","rcode":0,
  "answers":[],"ech":["cloudflare-ech.com"],"ttl":300,"uid":-1,"via":"fake","upstream":"dot","origin":"resolver","ms":14},
 {"t":"dns","ts":1764150000003,"qname":"example.org","qtype":"AAAA","rcode":2,
  "answers":[],"uid":1051,"via":"fake","origin":"engine","ms":4001,"err":"timeout"},
 {"t":"dns","ts":1764150000004,"qname":"example.org","qtype":"A","rcode":0,
  "answers":["edge.cdn.example","203.0.113.53"],"ttl":60,"uid":10234,"via":"passive",
  "origin":"resolver","ms":18,"flowId":1846},
 {"t":"dns_upstream","ts":1764150000500,"state":"failing","err":"tls_verify"},
 {"t":"events_dropped","ts":1764150040000,"n":42},
 {"t":"engine_error","ts":1764150200000,"code":"tun_read","fatal":true,"msg":"..."}
]
```

- **`flow_open`**: dopo il dial riuscito e prima dell'handshake con l'app, quindi prima di ogni byte del flusso (o insieme al `flow_close` per i dial falliti). `ts` è l'arrivo del primo pacchetto (SYN o primo datagramma) (ADR-063). `id` è un `uint32` unico per esecuzione di `Start` (Kotlin lo combina con la sessione). `src` è il lato dell'app nel TUN, `dst` la destinazione originale. `domain` e `geo` assenti se sconosciuti.
- **`flow_update`**: solo per i flussi con byte nuovi o metadati nuovi, al massimo ogni `flowUpdateIntervalMs`; un **unico timer** per tutti i flussi, attivo solo finché c'è almeno un flusso "sporco" (a riposo nessuna sveglia). Nella coda gli update dello stesso `id` si fondono.
- **Contatori assoluti** in `flow_update` e `flow_close` (`up`, `down`, non delta): un update perso o fuso non perde byte. Niente contatori di pacchetti: il forwarder lavora sugli stream.
- `domainSrc`: `sni` | `http` | `sni_outer` | `dns` | `none` (`quic` in M2). Priorità `sni` > `http` > `sni_outer` > `dns` (ADR-075, che cambia ADR-066). `domain` è un nome DNS in minuscolo senza punto finale, mai un IP letterale. **`dnsName`** (`flow_open`, o un `flow_update` se il nome arriva dopo): il nome della cache IP→nome per la destinazione, sempre conservato anche quando `domain` viene da un'altra sorgente; sulle CDN con IP condivisi può essere un altro sito. **`sniOuter`** (`flow_update` del ClientHello, solo con `ech: true`): il `server_name` esterno, sempre conservato. Con ECH: se il nome esterno **non** è un fronte ECH noto vale come uno SNI normale, `domain` = nome esterno con `domainSrc: "sni_outer"` (con ECH GREASE, il caso più comune, è il nome vero; con un ECH reale verso un fronte sconosciuto è il fronte), anche se il flusso aveva già un nome dal DNS; se è un fronte noto non nomina la destinazione: `echFront` = nome esterno (stesso formato di `domain`) e `domain` resta quello del DNS o assente. Fronti noti: tabella curata nel motore, `public_name` raccolti nella run dai record DNS `HTTPS`/`SVCB` con il parametro `ech` (ADR-072), `echFronts` della config. `echFront` è il server che riceve la connessione per conto del sito e **di solito** non è la destinazione: il `public_name` lo sceglie il titolare del dominio (può coincidere con il dominio stesso) e una risposta DNS in chiaro è falsificabile (ADR-072). Un `dnsName` arrivato dopo il ClientHello diventa `domain` solo se il flusso non ne ha. Con il DNS fittizio spento sono fronti noti la tabella curata, `echFronts` e i `public_name` delle risposte osservate passivamente. Eccezione (finding 44, ADR-081, da confermare dall'utente): un fronte imparato (run o `echFronts`) uguale al `dnsName` del flusso non nasconde un altro nome: `domain` = nome esterno con `sni_outer`, senza `echFront` (il nome è lo stesso che darebbe la regola generale, cambiano solo la sorgente ed `echFront`); i fronti della tabella curata restano sempre fronti. Un `dnsName` che manca all'apertura si cerca di nuovo nella cache al primo dato dell'app dei flussi TCP (ClientHello o richiesta HTTP); per l'UDP vale il valore all'apertura. `alpn` (primo valore offerto, solo se ASCII stampabile) ed `ech` compaiono solo nei flussi TCP con un ClientHello completo; il TLS si riconosce su qualsiasi porta, l'`Host` solo sulla porta 80 (ADR-067).
- `reason`: `fin` | `rst` | `idle` | `network_change` | `stop` | `error` | `dial_failed` (con `err` = una classe di `dialErrorsBy` o `protect`). Kotlin aggiunge `lost` per i flussi rimasti aperti di una sessione finita male. Un dial annullato da `OnNetworkChanged` o da `Stop` chiude con `network_change` o `stop` (senza `err`); un handshake con l'app fallito dopo il dial con `error`. I flussi UDP non hanno mai `fin` né `rst`. Dopo un errore fatale i flussi si chiudono con `stop` (ADR-063).
- `geo.acc`: `country` | `none` in M1 (`city` da M2, usata dalla mappa). `none` vale sia per gli indirizzi privati o speciali sia per un IP assente dai DB, e anche quando c'è solo l'ASN (`acc` descrive la posizione). `Stats.geo`: true se il DB è caricato e utilizzabile.
- **`dns`**: uno per risposta (fittizia o passiva). Ordine dei campi: `t`, `ts`, `qname`, `qtype`, `rcode`, `answers`, `ech`?, `ttl`?, `uid`, `via`, `upstream`?, `origin`, `ms`?, `flowId`?, `err`?. `ts` è l'istante in cui la risposta è stata scritta all'app (anche per i SERVFAIL del motore), non quello di emissione: l'evento può arrivare fino a 2 s dopo, il tempo di attendere `OwnerUID`; la cache IP→nome impara la risposta subito dopo la scrittura. `qname` è il nome della prima domanda (minuscolo, senza punto finale; byte non validi sono escapati, ma solo i nomi validi per ADR-067 entrano nella cache). `qtype` è il mnemonico (`A`, `AAAA`, `CNAME`, `HTTPS`, `SVCB`, `ANY`, …) o `TYPE<n>` (RFC 3597). `rcode` è quello dell'header. `answers` (sempre presente, al massimo 16) contiene gli indirizzi A/AAAA e i target CNAME della sezione answer, nell'ordine. `ech` (ADR-075): i `public_name` ECH validi dei record `HTTPS`/`SVCB` delle sezioni answer e additional, al massimo 16; esclude quelli uguali al nome chiesto o al proprietario del record (finding 44, ADR-081); assente se nessuno; Kotlin li salva in `ech_public_names`. `ttl` è il TTL minimo della sezione answer, assente se vuota. `via`: `fake` (query al DNS fittizio, di solito da `netd`; `uid` = `OwnerUID` sul 5-tupla della sessione, chiamato una volta per sessione in parallelo all'inoltro, -1 se non arriva entro 2 s; può essere `netd` o, se il resolver di sistema attribuisce il socket all'app, l'app stessa: da verificare in P12) o `passive` (risposta osservata su un flusso UDP/53 di un'app verso un altro server; `flowId` e `uid` del flusso, affidabile anche se di sistema). `upstream` (solo con `via: "fake"` e `origin: "resolver"`): `dot`, `network` (modo in chiaro) o `fallback` (in chiaro dopo un errore DoT). `origin` (sempre presente, ADR-051): `resolver` (risposta di un resolver, inoltrata o osservata; un `NXDOMAIN` del resolver, anche un blocco del filtro di Quad9, è sempre `resolver`), `engine` (SERVFAIL costruito dal motore, `rcode` 2, con `err`: `overload` (più di 64 query in volo), `no_servers`, oppure la classe dell'ultimo errore come in `dns_upstream`: `tls_verify`, `tls_handshake`, `timeout`, `refused`, `unreachable`, `permission`, `protect`, `other`) o `block` (riservato a M5, mai prodotto in M1). `ms`: con `fake`, dall'arrivo della query alla risposta scritta all'app, failover tra server e indirizzi compreso; con `passive`, dalla query con lo stesso ID vista sul flusso (assente se non c'è). Una risposta UDP troncata (TC) del DNS fittizio non produce evento né voci di cache: l'evento arriva dalla ripetizione su TCP, una volta sola (finding 49); una risposta passiva troncata si registra (dopo non c'è altro da osservare). Query e risposte senza domanda interpretabile non producono evento (`dnsMalformed`). La cache IP→nome si alimenta solo con risposte `NOERROR` il cui nome chiesto è valido (ADR-067), al massimo 32 indirizzi per risposta (ADR-082). Nessun IP né nome nei log a `warn`.
- **`dns_upstream`**: emesso solo quando cambia la coppia (`dotState`, `err`); mai per singola query, mai all'avvio né durante `Stop`: lo stato iniziale si legge da `Stats` (`idle` con `dot`, `off` altrimenti). Ogni pausa di più di 30 s produce `ok`→`idle` (connessione chiusa) e poi `idle`→`ok` alla query successiva: Kotlin tratta `idle` e `ok` come "funziona" e mostra un errore solo con `failing`. `state`: come `dotState`; `err` (solo con `failing`): `tls_verify` (certificato non valido per il nome, scaduto, non ancora valido o non emesso da una CA di sistema attiva; anche nessuna radice leggibile), `tls_handshake`, `timeout` (anche il limite di 4 s per query), `refused`, `unreachable`, `permission`, `protect`, `other`. Non viene mai scartato: a coda piena l'ultimo stato sostituisce il `dns_upstream` ancora in attesa (o entra oltre il limite, al massimo di uno). Nessun IP né nome nel campo né nei log a `warn`.
- **`events_dropped`**: la coda nel motore tiene al massimo 8192 eventi in attesa (update fusi per `id`); oltre, gli eventi nuovi si scartano, si contano in `eventsDropped` e il payload successivo contiene `events_dropped` con il numero. L'emissione non blocca mai il percorso dei pacchetti. È il primo elemento del payload successivo e conta nel limite di 1000. Un `engine_error` fatale non viene mai scartato. Mentre c'è un arretrato (payload pieni) i payload si susseguono senza attendere `batchIntervalMs`. Il motore non riusa il buffer del payload dopo il ritorno di `OnEvents` (ADR-065).
- **`engine_error.code`**: `tun_read` | `tun_write` | `panic` | `protect` | `stack`. Con `fatal: true` Kotlin ferma la VPN e notifica l'utente; con `false` il motore continua (ad esempio il panic di un singolo flusso). `msg` non contiene IP, domini o nomi di app.
- Tipi sconosciuti si ignorano in Kotlin; elementi malformati si scartano.

Eventi previsti più avanti: `stun` (M4, `{"t":"stun","ts":…,"flowId":…,"kind":"binding_request"}`), `trace_hop` e `trace_done` (M3), campi `rttMs` e `upstream` in `flow_open` (M2, M5).

## Da `api.1` ad `api.2`

`api.1` (M0) aveva `Start`, `Stop`, `IsRunning`, `OnNetworkChanged`, `Stats`, `Version`, il solo evento `engine_error`, le chiavi di config `mtu`, `logLevel`, `batchIntervalMs` e `OwnerUID` implementato da Kotlin ma mai chiamato. **Perché un nuovo livello e non un'aggiunta compatibile** (ADR-040): (1) con la chiave `fakeDns` Kotlin chiama `addDnsServer("10.111.222.2")`; un motore `api.1` ignorerebbe la chiave (le chiavi sconosciute si ignorano) e tutte le query verso l'IP fittizio andrebbero perse, cioè DNS rotto per tutto il profilo; (2) `OwnerUID` passa da "mai chiamato" a "chiamato per ogni flusso"; (3) `OnEvents` può bloccare. Inoltre `LoadGeoDB` ritorna ora anche i metadati e `Lookup(ip)` previsto in M0 diventa `LookupGeo(ipsJSON)` a lotti.

## Versionamento
`Version()` restituisce `engine/x.y.z+api.N`. Kotlin verifica `api.N` all'avvio, **prima** di aprire il TUN (ADR-035), con un'uguaglianza esatta (`EngineVersion.SUPPORTED_API_LEVEL`, 2 da P3): app e motore escono dalla stessa build, quindi un disallineamento è sempre un errore di build e la VPN non parte. Aggiungere funzioni, chiavi o campi senza cambiare il significato di quelli esistenti non incrementa `N`; rinominare, rimuovere o cambiare il significato sì. Ogni modifica di questo contratto aggiorna questo file nello stesso commit.
