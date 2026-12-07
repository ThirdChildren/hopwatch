# Strategia di test

## Automatici
| Livello | Dove | Comando |
|---|---|---|
| Go unit + race | `engine/` | `go test -race ./...` |
| Go fuzz (parser) | `engine/internal/sniff`, `dns`, `probe` | `go test -fuzz=Fuzz... -fuzztime=60s` |
| Go integration (netstack in memoria) | `engine/internal/stack` | `go test -tags integration ./...` |
| Kotlin unit | `android/**/src/test` | `./gradlew testDebugUnitTest` |
| Room: DAO, ingestor, schema | `android/core/data` (JVM, `BundledSQLiteDriver`) | `./gradlew :core:data:testDebugUnitTest` (in `make ci`, con `make check-schemas`) |
| Room: migrazioni (`MigrationTestHelper`) | `android/core/data/src/androidTest` | `./gradlew :core:data:connectedDebugAndroidTest` (emulatore, fuori da `make ci`, ADR-074) |
| Screenshot (mappa, schermate) | `android/feature/*` | Roborazzi/Paparazzi |
| Strumentali | emulatore API 29 e ultima stabile (AOSP `default`) | `./gradlew connectedDebugAndroidTest` (fuori da `make ci`, vedi sotto) |
| Script e dataset | `scripts/`, `data/`, `Makefile` | `make test-scripts` (check-paths anche UTF-16LE, `check-wrapper` con jar e `gradle-wrapper.properties` alterati), `make test-geodata` (fetch con cache, mirror e origine; controllo mensile con `GEODATA_TODAY`), entrambi in `make ci` |
| Lint di workflow e script | `.github/workflows/`, `data/*.sh`, `scripts/*.sh` | `make lint-workflows` (actionlint + shellcheck sui blocchi `run:`), `make lint-scripts`; fuori da `make ci` |

Fixture: `engine/testdata/*.pcap`, generate in un ambiente controllato e senza dati personali. Ogni fixture è descritta in `engine/testdata/README.md`.

### Test strumentale della VPN (M0, P6)
`android/app/src/androidTest/.../vpn/HopVpnServiceTest.kt`. Non fa parte di `make ci` (serve un emulatore) e si lancia in locale:
1. Emulatore AOSP senza Google (immagine `default`), headless: `emulator -avd <avd> -no-window -no-audio -no-snapshot -gpu guest` (con la GPU di default l'emulatore va in segfault).
2. Server HTTP sull'host, raggiungibile dall'emulatore come `10.0.2.2`: `python3 -m http.server 8765 --bind 127.0.0.1` da una directory vuota.
3. `make apk ENGINE_STAGE=...` (serve `engine.aar`), poi `cd android && ./gradlew connectedDebugAndroidTest` (con `JAVA_HOME` sul JDK 17 e `ANDROID_HOME`). Porta o host diversi: `-Pandroid.testInstrumentationRunnerArguments.hostHttpPort=<porta>` (e `hostHttpHost`).

Il test concede il consenso con `appops set dev.hopwatch ACTIVATE_VPN allow` (equivale al dialogo di sistema), avvia il servizio, verifica che la rete di default del processo sia la VPN, fa un GET HTTP verso l'host attraverso il motore (`tcpOpened` e `bytesDown` crescono, `protectErrors = 0`), ferma la VPN e verifica che la rete torni diretta. Un secondo test verifica che un secondo avvio con la VPN attiva venga ignorato. Da P7a (M1) il test verifica anche gli eventi `api.2`: dopo il GET arriva almeno un `flow_open`; dopo lo stop la run finisce (`runEnded`), i `flow_close` sono tanti quanti i `flow_open` e la pipeline non ha payload scartati né errori del consumatore. `dumpsys` mostra le righe `pipeline:` ed `events:` (solo contatori). Da P8a il test verifica anche Room: flussi scritti dall'ingestor, sessione chiusa con `stop`, nessun flusso aperto dopo lo stop, nessun `lost` né errore di scrittura; `dumpsys` mostra `ingest:` e `db:` (solo conteggi e percentuali; la riga `events:` è sostituita da `ingest:`). `HopDatabaseMigrationTest` (`:core:data`) gira sullo stesso emulatore.

**Verifica manuale sull'emulatore** (fatta in P6 su API 29 e 37): VPN avviata dalla Home (sulle immagini API 37 compaiono le richieste di notifiche e "Dispositivi nelle vicinanze"), poi il browser di test dell'immagine (`am start -a android.intent.action.VIEW -n org.chromium.webview_shell/.WebViewBrowserActivity -d https://example.org/`; le immagini AOSP non hanno `curl`, `toybox nc` sì) carica la pagina con la VPN attiva; dopo "Ferma" (dalla Home o dalla notifica) `tun0` sparisce e la pagina si carica direttamente. I contatori del motore, senza indirizzi, si leggono con `adb shell dumpsys activity service dev.hopwatch/.vpn.HopVpnService` (stato, `tcpOpened`, `bytesDown`, `dialErrors`, `protectErrors`).

Nota: su Android 10 (emulatore API 29) un aggiornamento con `adb install -r` da un APK **senza** `INTERNET` (quello di P2) lascia l'app senza rete: `socket()` fallisce con `EPERM` e ogni connessione riceve un RST (`dialErrors` sale). Con una disinstallazione e una nuova installazione funziona. Causa probabile: Android 10 non aggiorna la mappa BPF dei permessi di `netd` quando un aggiornamento aggiunge `INTERNET` (non verificato nel sorgente).

**Verifica manuale di P8a** (M1, API 37): con la navigazione la riga `db:` cresce; dopo lo stop, nel DB copiato con `run-as` la sessione ha `endReason = stop` e zero flussi aperti; dopo un `am force-stop` con la VPN accesa la sessione risulta `lost` alla riapertura. Query DNS a 0 fino a P7b e P5b.

**Verifica manuale di P7a** (M1, API 37): banner "build di debug" nella Home; dialogo dell'app prima di "Dispositivi nelle vicinanze"; always-on attivato dalle Impostazioni → "Stop" dalla notifica non aggiornata → `state: On(alwaysOn=true, …, stopIgnored=true)` e spiegazione nella Home. Scrivere `settings put secure always_on_vpn_app` non attiva always-on: serve la UI delle Impostazioni.

**Verifica manuale di P8b** (M1, API 37): dopo il traffico del browser di test e di `toybox nc` dalla shell, il DB copiato con `run-as` ha le righe `apps` per UID 2000 (`android.uid.shell:2000`, `isSystem`, senza package) e per il browser (package, etichetta), una riga `app_versions` e `appVersionCode` sui flussi del browser. Un flusso aperto a schermo spento (`input keyevent KEYCODE_SLEEP`) ha `screenOn = 0`; alla riaccensione `screenOnFlushes` sale a 1 nella riga `ingest:` di `dumpsys`. Impostazioni → "Usa l'accesso all'utilizzo" senza permesso apre la pagina di sistema; con `appops set dev.hopwatch GET_USAGE_STATS allow` lo stato diventa "Attivo" e i nuovi flussi hanno `appForeground` (1 per il browser in primo piano, 0 per la shell con Impostazioni in primo piano); prima resta `null`. `dumpsys` mostra anche `context:` e `retention:`. `HopVpnServiceTest` verifica `apps`/`app_versions`/`appVersionCode` per il flusso del proprio processo. L'avvio da `am start-foreground-service` non è possibile (`BIND_VPN_SERVICE`): si usa la Home. Da verificare sul Pixel: revoca della VPN da un'altra VPN (sessione `revoke`, non `fatal`), accesso all'utilizzo concesso dalla UI di GrapheneOS, aggiornamento reale di un'app (nuova riga `app_versions`), `getPackagesForUid` senza `QUERY_ALL_PACKAGES`.

**Lista delle connessioni (P9a)**, emulatore API 37 headless: VPN attiva, traffico dal browser di test (`WebViewBrowserActivity`) e connessioni lunghe con `adb shell 'nohup sh -c "(sleep 90) | toybox nc example.org 80" &'`; Home → "Connessioni". Live: righe con icona, nome o IP, ↑/↓, durata che cresce, "incerto" sui flussi `sni_outer`. Storico: ultime 24 h senza i tentativi falliti (con l'IPv6 irraggiungibile `dumpsys` conta `dialFailed`, la lista non li mostra). Tocco su una riga → dettaglio (porta sorgente, sessione, testo del nome incerto e nota ECH); Indietro → lista nella stessa posizione; Indietro → Home. Lingua: `cmd locale set-app-locales dev.hopwatch --locales it-IT` (ripristino con `--locales ''`). Dopo P7b ripetere con il DNS fittizio attivo per le query correlate, paese/ASN e "altro nome dal DNS". I test JVM di `:feature:connections` verificano anche che mappatura, icone e trasformazioni del Paging non girino sul main thread (`MainThreadWorkTest`).

**DNS fittizio, Private DNS e GeoIP (P7b)**: da P7b `HopVpnServiceTest.resolvesThroughTheFakeDnsAndNamesTheNextFlow` richiede Internet sull'emulatore (argomento `dnsTestName`, default `example.com`). Verifica: DNS della VPN = 10.111.222.2; `InetAddress.getByName` risolve; `dnsQueries` sale; `udpOpened` invariato; riga `dns_queries` `fake` con `err` null; nessun flusso verso il DNS fittizio; il flusso verso l'IP ha il dominio e, se GeoIP è caricato, il paese. Il test si salta con "Intercetta DNS" spento. Rilanciato dopo le correzioni della revisione privacy (commit `442009d` del branch, 2026-12-06): 3/3 verdi, con `HopDatabaseMigrationTest` e `LargeSnapshotTest`. **Verifica manuale di P7b** (API 37, 2026-12-06): Home con la card GeoIP (mesi) e la card DNS; navigazione → `dumpsys` con `dnsQueries` > 0, `udpOpened` = 0, `dns: intercept=true privateDns=off_or_opportunistic`; `svc wifi disable` → `networkChanges` 1, DNS funzionante; `settings put global private_dns_specifier dns.quad9.net` e `private_dns_mode hostname` → `privateDns=strict` e testo Strict (ripristinare con `settings delete global private_dns_mode` e `private_dns_specifier`); "Intercetta DNS" spento → `DnsAddresses: []` nel log di ConnectivityService, `dnsQueries=0`. Da verificare sul Pixel: `StrictNotApplied`, always-on al boot con l'attesa dei GeoIP, zona link-local IPv6, "GeoIP non disponibile" su device, ripiego di `Unknown` dopo 3 s e lista vuota alla perdita della rete (verifica manuale fatta prima delle correzioni della revisione).

**Filtri e posizione delle liste (P9b).** Con almeno 150 flussi distinguibili (per esempio `for i in $(seq 10 99); do (head -c $i /dev/zero | timeout 1 toybox nc 10.0.2.2 <porta> &); done` da `adb shell`): (1) nome: digitare, la lista cambia circa 300 ms dopo l'ultimo tasto; "Azzera filtri" compare per primo; (2) App e Paese: il menu mostra solo le voci dell'intervallo, con il conteggio; (3) protocollo UDP senza flussi UDP: messaggio "nessuna connessione corrisponde ai filtri"; (4) "Mostra tentativi falliti" cambia l'hint e la lista; (5) intervallo "Ultima ora" e giorni scelti (nessun giorno futuro): la lista torna in cima; (6) scorrere a metà dello Storico, aprire un dettaglio e tornare indietro, poi cambiare scheda e tornare, poi mandare l'app in background e riaprirla: stesse righe nella stessa posizione; (7) con lo Storico visibile i flussi nuovi compaiono entro 5 s. Verificato sull'emulatore API 37 il 2026-12-06 (menu Paese senza dati GeoIP).

**DoT lato app (P7c)**: `HopVpnServiceTest` richiede Internet dall'emulatore anche verso la porta 853. L'argomento `dotResolver` (chiave di `DnsResolver`, default `quad9`) sceglie il preset dei test che risolvono nomi: Quad9 può rispondere REFUSED a tutto per periodi limitati (visto dalla rete di sviluppo il 2026-12-06, anche fuori dall'emulatore; il giorno dopo rispondeva normalmente); in quel caso usare `-Pandroid.testInstrumentationRunnerArguments.dotResolver=cloudflare`, e la Home deve mostrare la card "Il resolver DNS rifiuta le query". `anUnreachableCustomResolverFailsAndTheHomeIsTold` usa `10.0.2.2:853`, dove non deve ascoltare nulla. Emulatore API 37, 2026-12-06: 6/6 verdi con `dotResolver=cloudflare` (`dotResolvesAndNothingGoesToPort53`, `aNewResolverAppliesWithoutRestartingTheVpn`, `anUnreachableCustomResolverFailsAndTheHomeIsTold` e i 3 precedenti). **Verifica manuale di P7c**: Home con la card d'errore (personalizzato irraggiungibile, causa "connection refused"), notifica che cambia e torna normale, "Usa il DNS della rete" senza riavvio, passaggio a Cloudflare dalle Impostazioni senza riavvio, form personalizzato con errori, "Informazioni → Connessioni di HopWatch", `dumpsys` senza nome né IP del resolver. Non verificati: navigazione con Quad9 nel periodo dei REFUSED, card REFUSING da capo a fondo (solo test JVM: un resolver DoT locale richiederebbe un certificato di una CA pubblica), fallback acceso con resolver bloccato, `StrictNotApplied` e la sua notifica (solo sul Pixel), testi italiani a schermo, causa `permission` senza `ACCESS_LOCAL_NETWORK`.

**Misura della CPU delle liste (P9b; da ripetere sul Pixel in P12).** Build release con `profileable` solo nella copia di lavoro e chiave usa e getta; disinstallare l'app prima di installare. DB popolato uguale per base e build nuova: una settimana a 8000 flussi al giorno (60 app, 20 paesi), caricato con adb root nella cartella dell'app (proprietario e `restorecon`), poi misura in unroot. Carico A: 10 connessioni aperte, a ognuna il server sull'host manda 100 B/s (il motore emette un `flow_update` per flusso ogni ~5 s: un flush ogni ~5 s). Carico B: A più una connessione breve al secondo (un flush al secondo). Tick del processo da `/proc/<pid>/stat` in finestre di 60 s dopo un riscaldamento. Emulatore API 37, dicembre 2026, base `a27bf62` contro il commit di P9b dopo la revisione: Live A 1,4–1,5 % → 0,9 %; Live B 5,1–5,5 % → 4,5–4,8 % (la lista cambia davvero ogni secondo); Storico 24 h A 1,3–1,4 % → 1,3 %; Storico 24 h B 5,9–6,6 % → 3,3–3,5 %; dettaglio sopra lo Storico B 4,3–4,6 % → 1,4 % (pavimento motore più ingestione); Storico 7 giorni (solo build nuova) A 1,2 %, B 3,9–6,3 %, con il 37 % dei campioni nel COUNT di Room (`queryItemCount`, circa 180 ms per refresh; finding 80). Obiettivo ≤ 5 % di un core.

**Snapshot di riferimento ed "Elimina tutti i dati" (P10a)**, emulatore API 37, build debug, VPN attiva: (1) Home → "Registrazione di riferimento" → "Inizia registrazione", nome, "5 minuti (solo debug)"; (2) traffico (`adb shell am start -n org.chromium.webview_shell/.WebViewBrowserActivity -d https://www.example.org`); (3) dopo la fine prevista e un flush: notifica "Registrazione di riferimento terminata" (`dumpsys notification --noredact`, id 3), una sola; (4) "Crea ora" (in debug dopo 2 minuti): lo snapshot compare in elenco e la notifica sparisce; (5) Esporta: dialogo, poi il picker; salvare in Download, `adb pull`, nessun IPv4/IPv6 nel file (grep); (6) "Importa uno snapshot" con lo stesso file: compare come "Importato"; il riexport è identico (`cmp`); (7) con la VPN accesa (o always-on) "Elimina tutti i dati" è disabilitato e spiega perché; (8) VPN ferma (disattivare prima always-on, se impostato), "Elimina tutti i dati", Conferma: "Dati eliminati."; (9) `run-as dev.hopwatch ls -la databases`: WAL di 0 byte; `grep -a` dei nomi visti su `.db` e `-wal`: 0 occorrenze; al riavvio della VPN la riga `db:` mostra `flows=0 apps=0`; (10) ripristinare always-on se era attivo. Verificato il 2026-12-05 (build prima delle correzioni delle revisioni). `LargeSnapshotTest` (`./gradlew :core:data:connectedDebugAndroidTest`, `AndroidSQLiteDriver`): import ed export di uno snapshot sintetico di ~13,8 MB, risultato identico; la lettura dell'intera riga fallisce con `SQLiteBlobTooBigException` (motivo della lettura a pezzi, ADR-085). Da verificare sul Pixel: `os.name` su GrapheneOS, notifica con la build release, minimo di 24 h in release, completamento della geo con i DB reali (dopo P7b).

### CI dei dataset (M1, P11)

- `data/test-fetch.sh` fa girare `fetch-geodata.sh` e `check-geodata-age.sh` contro un server HTTP locale (127.0.0.1) che fa da DB-IP, Natural Earth, pagine di DB-IP e mirror; i file sono sintetici e `GEODATA_MIRROR` è sempre impostata, quindi l'autotest non contatta mai GitHub né DB-IP.
- Il passo di pubblicazione del job `geodata-mirror` (comandi `gh` in `ci.yml`) **non** ha un autotest (ADR-048): lo controllano `make lint-workflows` (shellcheck), la revisione `privacy-reviewer` e la verifica su GitHub dopo il merge (prima release creata, secondo push senza cambiamenti). Una prova locale con un `gh` finto, non versionata, è descritta nella consegna di P11.
- `check-paths` con l'identità del runner: `HOME=/home/runner` e uno stub di `id -un` nel `PATH`, sugli APK veri (procedura di ADR-025), da ripetere quando cambiano le dipendenze o i dataset: un dataset che contiene la parola `runner` farebbe fallire l'APK di release in CI, senza eccezioni possibili.

### Misura della CPU della UI (M1, P1)
Build di misura: `make apk-release ENGINE_STAGE=…` con `<profileable android:shell="true"/>` aggiunto nell'`<application>` del manifest **solo nella copia di lavoro** (mai committato). Poi `zipalign -f -P 16 4` e `apksigner sign` con una chiave usa e getta generata in una cartella `/var/tmp/hopwatch-<passo>-key` (700), cancellata alla fine; mai la chiave di release. Installazione pulita (`adb uninstall dev.hopwatch`: la firma cambia), `appops set dev.hopwatch ACTIVATE_VPN allow`, avvio della VPN dalla Home, 20 s di assestamento.
- Tick: `utime + stime` (campi 14 e 15) di `/proc/<pid>/stat` e di `/proc/<pid>/task/*/stat` all'inizio e alla fine di 60 s (`CLK_TCK = 100`, quindi 60 tick = 1 % di un core). Controllo con l'app in background.
- Profilo: `adb shell simpleperf record --app dev.hopwatch -e cpu-clock -f 1000 -g --duration 60 -o /data/local/tmp/x.data`, poi `simpleperf report -i … --sort comm` e `--comms dev.hopwatch --children --sort symbol`. Sull'emulatore senza `--app` (`-p <pid>`) simpleperf non ha i permessi; servono `cpu-clock`, gli eventi hardware non ci sono.
- `dumpsys gfxinfo dev.hopwatch reset` prima e `Total frames rendered` dopo: 0 frame con ricomposizioni in corso significa che cambia lo stato ma non il disegno.
- L'emulatore x86_64 su un host veloce è ≈ 6 volte più rapido del Pixel a riposo (Home debug di M0: 0,73 % contro 4,6 %): sull'emulatore vale il confronto prima/dopo, il valore assoluto si misura sul Pixel.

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
