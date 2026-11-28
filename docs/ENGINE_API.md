# API del motore (gomobile)

Il package Go `engine/mobile` (nome gomobile `mobile`; con `-javapkg dev.hopwatch.engine` la classe Java è `dev.hopwatch.engine.mobile.Mobile`) è l'**unico** punto di contatto tra Kotlin e Go. Contiene solo glue: valida l'input, converte e delega a `internal/`.

> Il contratto va riportato anche nei doc comment, in inglese, di `engine/mobile`, così resta leggibile accanto al codice.

Vincoli gomobile: tipi ammessi `string`, `[]byte`, `bool`, `int`, `int32`, `int64`, `float64`, `error`, struct esportate con campi di quei tipi e interfacce con metodi di quei tipi. **Niente slice di struct, niente map.** Per i dati strutturati si usano payload `[]byte` (JSON nella v1; protobuf se il profiling lo giustifica).

## Interfacce implementate da Kotlin

```go
// Controller is implemented by the Android VpnService.
type Controller interface {
    // Protect excludes the socket from the VPN (VpnService.protect). Must be
    // called before connect(). Returns false if protection failed.
    Protect(fd int32) bool
    // OwnerUID resolves the app owning a connection (ConnectivityManager.
    // getConnectionOwnerUid). proto: 6=TCP, 17=UDP. Returns -1 if unknown.
    OwnerUID(proto int32, srcIP string, srcPort int32, dstIP string, dstPort int32) int32
}

// EventSink receives batched events. payload is a JSON array (see below).
type EventSink interface {
    OnEvents(payload []byte)
}
```

## Funzioni esportate

```go
func Start(tunFd int32, configJSON string, c Controller, s EventSink) error
func Stop() error
func IsRunning() bool
func UpdateConfig(configJSON string) error      // DNS upstream, probe policy, log level
func SetUpstreamWireGuard(wgConfig string) error // "" = diretto
func OnNetworkChanged() error
func LoadGeoDB(kind string, path string) error   // kind: country|city|asn|ixp
func Lookup(ip string) string                     // JSON GeoInfo (per la UI)
func Trace(dstIP string, optsJSON string) (int64, error) // asincrono: ritorna traceId; risultati come eventi
func CancelTrace(traceID int64)
func StartPcap(path string, snaplen int32) error
func StopPcap() error
func Stats() string                               // JSON: flussi attivi, pps, bps, errori
func Version() string
```

## Stato di implementazione per livello API

| Livello | Milestone | Funzioni ed eventi |
|---|---|---|
| `api.1` | M0 | `Controller` (completo; `OwnerUID` implementato da Kotlin ma non ancora chiamato), `EventSink`, `Start`, `Stop`, `IsRunning`, `OnNetworkChanged`, `Stats`, `Version`; evento `engine_error` |
| aggiunte compatibili | M1+ | `UpdateConfig`, `LoadGeoDB`, `Lookup` e gli eventi `flow_*`, `dns` (M1); `stun` (M4); `Trace`, `CancelTrace`, `trace_*` (M3); `SetUpstreamWireGuard` (M5); `StartPcap`, `StopPcap` (M8) |

Aggiungere funzioni o campi è compatibile e non incrementa `N`; rinominare, rimuovere o cambiare il significato sì.

## Semantica (da `api.1`)
- **Proprietà del fd**: `Start` diventa proprietario di `tunFd` (Kotlin usa `ParcelFileDescriptor.detachFd()`) e lo chiude **sempre**, anche quando ritorna errore. Kotlin non lo chiude mai.
- **Modalità del fd**: il fd può essere bloccante o non bloccante. Il motore lo mette in `O_NONBLOCK` da solo (`fdbased.New` di gVisor) e lo legge con `ppoll` più un eventfd di stop, quindi Kotlin **non** chiama `Builder.setBlocking` (verificato in P5, `docs/plans/M0.md` §5).
- `Start` non blocca: prepara lo stack, avvia le goroutine e ritorna. Errore se il motore è già attivo o la config non è valida.
- `Stop` è idempotente e blocca finché tutte le goroutine sono terminate (massimo 3 s); chiude i socket upstream e il fd. Non va chiamato dal thread di una callback.
- `Protect` viene chiamato prima di `connect()` su thread Go; se ritorna `false` la connessione viene abortita (RST all'app) e conta in `protectErrors`.
- `OnEvents` va gestito senza lavoro pesante sul thread chiamante (accodare e basta).
- `OnNetworkChanged` chiude tutte le connessioni upstream (RST verso le app TCP, chiusura delle associazioni UDP).
- Kotlin chiama `Start`, `Stop` e `Stats` da `Dispatchers.IO`, mai dal main thread.
- A motore fermo: `Stop` ritorna `nil`, `IsRunning` `false`, `OnNetworkChanged` è un no-op che ritorna `nil`, `Stats` restituisce lo schema completo con tutti i contatori a zero.
- `Start` ritorna errore anche con `tunFd < 0` (nulla da chiudere) e con `Controller` o `EventSink` nil (con `tunFd` valido lo chiude comunque). Lato Java ogni `error` diventa un'eccezione (`throws Exception`).
- **Errore del TUN** (lettura fallita, oppure 3 scritture consecutive fallite con errori non transitori): il motore emette subito `engine_error` con `fatal: true` e si ferma da solo, chiudendo anche il fd. `IsRunning` diventa `false` e `Stats` torna a zero. Kotlin ferma la VPN e chiama comunque `Stop` (idempotente), da `Dispatchers.IO` e mai dentro `OnEvents`. Un nuovo `Start` dopo un arresto fatale è ammesso.
- `Protect` rifiutato: ogni socket conta in `protectErrors`, ma si emette un solo `engine_error{code:"protect", fatal:false}` per esecuzione.
- Da P5 di M0 `Start` avvia davvero il forwarding (TCP dial-first, UDP per 5-tupla, ICMP non inoltrato, multicast e broadcast scartati; ADR-012, ADR-019, ADR-027).

## `Stats()` (da `api.1`)

```json
{ "uptimeMs": 120000, "tcpActive": 12, "udpActive": 3, "tcpOpened": 456, "udpOpened": 78,
  "bytesUp": 1048576, "bytesDown": 8388608, "dialErrors": 4, "protectErrors": 0,
  "udpDropped": 0, "nonUnicastDropped": 2 }
```
Significato dei campi:
- `tcpActive`/`udpActive` sono i flussi aperti in questo momento; `tcpOpened`/`udpOpened` quelli aperti dall'avvio, cioè quelli con l'upstream connesso (un dial fallito non conta).
- `bytesUp`/`bytesDown` contano i byte di payload app → upstream e upstream → app, senza gli header.
- `dialErrors` conta i dial upstream falliti per un motivo diverso dalla protezione; `protectErrors` i socket che la piattaforma non ha protetto (nessun `connect()` eseguito).
- `udpDropped` conta i pacchetti delle nuove associazioni UDP rifiutate perché si è raggiunto il limite di 4096.
- `nonUnicastDropped` conta i pacchetti verso multicast, broadcast o indirizzi non specificati.

Le milestone successive aggiungono campi (ad esempio pps/bps), senza rimuovere quelli esistenti.

## Config (`configJSON`)

In `api.1` (M0) si usano solo `mtu`, `logLevel` e `batchIntervalMs`; le chiavi sconosciute vengono ignorate. In M0 non c'è DNS fittizio (ADR-013).

| Chiave | Default | Valori ammessi in `api.1` |
|---|---|---|
| `mtu` | 1500 | intero in [1280, 9000] |
| `logLevel` | `warn` | `debug`, `info`, `warn`, `error` (maiuscole/minuscole indifferenti) |
| `batchIntervalMs` | 500 | intero in [50, 10000] |

Stringa vuota, `{}` e `null` equivalgono alla configurazione di default; una chiave assente o `null` prende il default. Un valore fuori intervallo, di tipo sbagliato o un JSON malformato fanno fallire `Start`. Dimensione massima di `configJSON`: 64 KiB. I messaggi d'errore non riportano i valori ricevuti.

```json
{
  "dnsUpstream": "system|1.1.1.1|9.9.9.9|doh:https://dns.quad9.net/dns-query",
  "fakeDns": "10.111.222.2",
  "mtu": 1500,
  "probes": { "passiveRtt": true, "activeRtt": false, "traceroute": "off|manual|auto", "allowDirectWithUpstream": false },
  "flowUpdateIntervalMs": 5000,
  "batchIntervalMs": 500,
  "logLevel": "warn"
}
```

## Eventi (`OnEvents` payload)

Array JSON di oggetti con un campo `t` (tipo). Tutti i timestamp sono in **ms epoch UTC**.

```json
[
 {"t":"flow_open","id":1842,"ts":1764150000123,"uid":10234,"proto":6,
  "src":"10.111.222.1:48211","dst":"203.0.113.53:443",
  "domain":"g.whatsapp.net","domainSrc":"sni","alpn":"h2",
  "geo":{"cc":"IT","city":"Milan","lat":45.46,"lon":9.19,"acc":"city","asn":32934,"org":"Facebook, Inc.","ixp":null},
  "rttMs":7.4,"upstream":"direct"},
 {"t":"flow_update","id":1842,"ts":1764150005123,"up":5120,"down":20480,"pu":12,"pd":20},
 {"t":"flow_close","id":1842,"ts":1764150030000,"up":6144,"down":40960,"pu":15,"pd":44,"reason":"fin"},
 {"t":"dns","ts":1764150000001,"qname":"g.whatsapp.net","qtype":"A","answers":["203.0.113.53"],"rcode":0,"ttl":60},
 {"t":"stun","ts":1764150100000,"flowId":1900,"kind":"binding_request"},
 {"t":"trace_hop","traceId":7,"ttl":3,"ip":"198.51.100.1","rttMs":[5.1,5.3,5.0],"geo":{...},"rdns":"hop3.example.net"},
 {"t":"trace_done","traceId":7,"dst":"203.0.113.53","reached":true,"hops":11},
 {"t":"engine_error","ts":1764150200000,"code":"tun_read","fatal":true,"msg":"..."}
]
```

- `engine_error.code`: `tun_read` | `tun_write` | `panic` | `protect` | `stack`. Con `fatal: true` Kotlin ferma la VPN e notifica l'utente; con `false` il motore continua (ad esempio il panic di un singolo flusso). `msg` non contiene IP, domini o nomi di app.

- `domainSrc`: `dns` (dalla cache) | `sni` | `quic` | `none`.
- `geo.acc`: `city` | `country` | `none` (precisione del dato, usata dalla mappa).
- Il motore **non** conosce package, label, profilo, schermo o app in primo piano: li aggiunge Kotlin.

## Versionamento
`Version()` restituisce `engine/x.y.z+api.N`. Kotlin verifica `api.N` all'avvio. Ogni modifica incompatibile di eventi o funzioni incrementa `N` e aggiorna questo file nello stesso commit.
