# Strategia di test

## Automatici
| Livello | Dove | Comando |
|---|---|---|
| Go unit + race | `engine/` | `go test -race ./...` |
| Go fuzz (parser) | `engine/internal/sniff`, `dns`, `probe` | `go test -fuzz=Fuzz... -fuzztime=60s` |
| Go integration (netstack in memoria) | `engine/internal/stack` | `go test -tags integration ./...` |
| Kotlin unit | `android/**/src/test` | `./gradlew testDebugUnitTest` |
| Room migrazioni | `android/core/data` | `./gradlew :core:data:testDebugUnitTest` |
| Screenshot (mappa, schermate) | `android/feature/*` | Roborazzi/Paparazzi |
| Strumentali | emulatore API 34+ | `./gradlew connectedDebugAndroidTest` |

Fixture: `engine/testdata/*.pcap`, generate in un ambiente controllato e senza dati personali. Ogni fixture è descritta in `engine/testdata/README.md`.

## Manuali su Pixel / GrapheneOS (checklist per milestone)

**Base (M0–M1)**
- [ ] Avvio della VPN, consenso, notifica persistente.
- [ ] Navigazione con Vanadium e streaming video: nessun errore, velocità annotata.
- [ ] Riavvio del telefono con "VPN sempre attiva": la cattura riparte.
- [ ] Cambio Wi-Fi → altra rete Wi-Fi (e mobile, quando ci sarà la SIM): le connessioni si ristabiliscono.
- [ ] App con il permesso Rete revocato: nessun flusso attribuito a quell'app.
- [ ] Le connessioni di sistema GrapheneOS sono riconosciute ed etichettate.
- [ ] Secondo profilo: HopWatch installato lì vede solo quel profilo.
- [ ] (M0) WhatsApp e Telegram: testo e foto; push ricevute a schermo spento dopo ≥ 30 minuti.
- [ ] (M0) Rete solo IPv4: `curl -6` fallisce in < 200 ms, nessuno stallo nelle pagine.
- [ ] (M0) "VPN sempre attiva" + "Blocca connessioni senza VPN": dopo il riavvio la VPN riparte da sola, con notifica.
- [ ] (M0) `ping` da Termux non riceve risposte sintetiche (ICMP non inoltrato in M0).

**Mappa e hop (M2–M3)**
- [ ] Destinazioni note (es. un server in Italia, uno negli USA) nella posizione corretta.
- [ ] Un servizio anycast (es. resolver pubblico) marcato correttamente.
- [ ] Il traceroute verso 3 destinazioni produce hop coerenti con `tracepath` da PC sulla stessa rete.
- [ ] IXP italiani riconosciuti quando attraversati.

**Chiamate (M4)** — servono due telefoni
- [ ] WhatsApp 1:1 con "Proteggi indirizzo IP nelle chiamate" **disattivato** → avviso.
- [ ] Stessa chiamata con la protezione **attiva** → nessun avviso.
- [ ] Chiamata di gruppo WhatsApp → nessun avviso.
- [ ] Telegram con peer-to-peer "Mai" → nessun avviso; con "Tutti" → avviso.
- [ ] Signal con "Inoltra sempre le chiamate" attivo/disattivo.

**WireGuard (M5)**
- [ ] Import della config, connessione, IP pubblico = server VPN.
- [ ] Traceroute bloccato con la spiegazione (policy di default).
- [ ] Kill del processo → nessuna fuga di traffico se il blocco senza VPN è attivo.

## Verifica con Wireshark
1. Hotspot da un PC o mirror sul router; cattura con Wireshark.
2. Sul telefono, export PCAP dalla stessa sessione.
3. Confronta: elenco dei flussi (5-tupla post-NAT), byte ±5%, domini (SNI/DNS).

## Prestazioni e batteria
- Throughput: download di un file da 1 GB con e senza HopWatch (stessa rete, 3 ripetizioni). In più `iperf3` da Termux verso un PC della LAN (TCP `-P 4`, `-R`, UDP `-b 200M`), senza servizi di terze parti (protocollo in `docs/plans/M0.md` §7).
- Latenza: mediana di `curl -w '%{time_connect}'` verso un server HTTP della LAN, con e senza VPN. Il `ping` è utilizzabile solo quando il motore inoltrerà ICMP.
- Batteria: 8 ore di standby notturno, `adb shell dumpsys batterystats --charged` prima e dopo; confronto con una notte senza VPN.
- Obiettivi: vedi `PRD.md` §6.
