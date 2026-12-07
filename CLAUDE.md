# CLAUDE.md — HopWatch

HopWatch è un'app Android (APK, sideload) che **monitora tutte le connessioni di rete del telefono**, le attribuisce all'app che le ha aperte, le geolocalizza e le disegna su una **mappa del mondo con percorsi e hop**. Il target principale è un **Pixel con GrapheneOS**, senza Google Play Services.

L'app analizza i **metadati** (chi, verso dove, quando, quanto). Non legge i contenuti cifrati: WhatsApp, Telegram e simili restano opachi, ed è giusto così. Il valore sta nell'interpretazione dei metadati (vedi `docs/PRD.md`).

> Nome provvisorio: "HopWatch". Package: `dev.hopwatch`. Rinominabile.

---

## Regole d'oro (non negoziabili)

1. **Nessun dato lascia il telefono.** Niente telemetria, analytics, crash reporting remoto. Le uniche connessioni dell'app sono:
   - quelle inoltrate per conto delle altre app;
   - le query DNS delle app inoltrate dal DNS fittizio, solo con "Intercetta DNS" attivo (default): in DNS over TLS (porta 853) verso il resolver scelto (Quad9 di default; Quad9 senza filtro, Cloudflare o personalizzato), con indirizzi IP letterali, senza risoluzioni per trovarlo e con connessioni aperte solo quando arriva una query (niente prefetch né sonde); oppure in chiaro (porta 53) verso i DNS della rete se l'utente sceglie "DNS della rete" o, solo per le query che falliscono in DoT, se accende il fallback. Non sono flussi di un'app: sono elencate in "Informazioni → Connessioni di HopWatch" con il nome del resolver. Con l'upstream WireGuard (M5) devono passare nel tunnel come le connessioni inoltrate;
   - le sonde di misura avviate dall'utente o abilitate esplicitamente (RTT, traceroute);
   - l'aggiornamento dei database GeoIP, solo su azione esplicita dell'utente.
2. **Zero dipendenze Google proprietarie**: niente Play Services, Firebase, Crashlytics, ML Kit, Google Maps SDK. AndroidX/Jetpack va bene (open source, nessuna rete).
3. **Privacy by default**: tutto ciò che genera traffico extra o è invasivo parte **disattivato** (traceroute attivo, tile mappa online, MITM).
4. **Mai far trapelare traffico fuori dalla VPN upstream**: se l'upstream WireGuard è attivo, le sonde dirette sono disabilitate, perché rivelerebbero le destinazioni all'operatore. Vedi `docs/features/10-upstream-wireguard.md`.
5. **Onestà sui limiti**: la UI deve dire chiaramente cosa *non* può vedere (VoLTE/SMS, posizione dalle celle, connectivity check di GrapheneOS, altri profili). Vedi `docs/THREAT_MODEL.md`.
6. **I dati catturati sono sensibili** (equivalgono a una cronologia di navigazione): solo storage interno dell'app, retention configurabile, export solo su azione dell'utente.
7. **Prestazioni e batteria**: niente JNI per singolo pacchetto; eventi a batch dal motore Go. Niente I/O sul main thread.

---

## Stack

| Livello | Tecnologia | Note |
|---|---|---|
| Motore di rete | **Go** + **gVisor netstack** | stack TCP/IP userspace, forwarder TCP/UDP |
| VPN upstream | **wireguard-go** (`tun/netstack`) | inoltro opzionale al provider VPN dell'utente |
| Bridge | **gomobile bind** → `engine.aar` | API in `docs/ENGINE_API.md` |
| App | **Kotlin**, **Jetpack Compose**, Material 3 | minSdk 29, target = ultima stabile |
| Persistenza | **Room** (SQLite) | schema in `docs/DATA_MODEL.md` |
| Async | Coroutines + Flow | |
| DI | **Grafo manuale** (`AppGraph`) | niente Hilt né altri framework di DI (ADR-049) |
| Mappa | **MapLibre Native Android** | basemap offline Natural Earth; tile online opt-in |
| GeoIP | **DB-IP Lite** (MMDB, CC BY 4.0) | country + ASN nell'APK, city opzionale |
| Permessi avanzati | **Shizuku** (opzionale) | AppOps per correlare l'accesso alla posizione |

Le motivazioni sono in `docs/DECISIONS.md`.

---

## Struttura del repository (target)

```
hopwatch/
├── CLAUDE.md
├── Makefile                 # engine, geodata, apk, test
├── engine/                  # Go
│   ├── go.mod
│   ├── mobile/              # UNICO package esposto a gomobile (API pubblica)
│   └── internal/
│       ├── engine/          # ciclo di vita, config, stats, errori (orchestrazione)
│       ├── tun/             # link endpoint fdbased sul fd del TUN
│       ├── stack/           # setup gVisor netstack, forwarder TCP/UDP
│       ├── flow/            # tracker dei flussi (5-tuple), contatori, eventi
│       ├── dns/             # parsing, cache IP→nome, resolver upstream
│       ├── sniff/           # TLS ClientHello SNI, QUIC Initial SNI, STUN
│       ├── geo/             # lettura MMDB (country, city, asn), IXP
│       ├── probe/           # RTT passivo/attivo, traceroute (UDP+IP_RECVERR)
│       ├── upstream/        # dialer diretto (protect) e WireGuard
│       ├── detect/          # rilevatori (es. IP esposto nelle chiamate)
│       └── pcap/            # writer PCAP/PCAPNG opzionale
├── android/
│   ├── settings.gradle.kts
│   ├── app/                 # Activity, navigazione, VpnService, notifiche
│   ├── core/engine/         # wrapper Kotlin dell'aar Go
│   ├── core/data/           # Room, repository, retention
│   ├── core/model/          # modelli di dominio
│   ├── feature/connections/ # lista connessioni, dettaglio, filtri
│   ├── feature/map/         # mappa mondo, archi, hop, plausibilità
│   ├── feature/insights/    # anomalie, diff aggiornamenti, aziende, giurisdizioni
│   └── feature/settings/
├── data/                    # script per scaricare/convertire i dataset (non committare i DB)
└── docs/
```

---

## Comandi

Tenerli allineati qui. Motore Go (P1 di M0), Android (P2), CI (P3), dataset (P4) e VpnService (P6) sono coperti.

```bash
# Motore Go (target del Makefile alla radice; `make help` li elenca)
make test-engine   # gofmt -l vuoto, go mod tidy -diff, go vet ./..., check-engine-deps, go test -race ./...
make check-engine-deps   # engine/linked-packages.txt = package non standard linkati in libgojni.so
                         #   (go list -deps per android arm64/arm/amd64 + glue gomobile; non serve l'NDK)
make engine-deps-update  # rigenera engine/linked-packages.txt: prima verificare in docs/DATA_SOURCES.md
                         #   la licenza di ogni modulo nuovo (ADR-047, ADR-055)
make engine-tools  # gomobile e gobind in .tools/bin, alla versione di golang.org/x/mobile in engine/go.mod
make engine        # gomobile bind (arm64 + arm + amd64, -androidapi 29, -javapkg dev.hopwatch.engine, 16 KB)
                   #   da una copia neutra in ENGINE_STAGE (/var/tmp/hopwatch-build/engine, TMPDIR accanto), ADR-023
                   #   -> android/core/engine/libs/engine.aar (non versionato)
make check-16k     # ABI arm64-v8a, armeabi-v7a, x86_64 presenti; LOAD a 16 KB solo per i 64 bit
make check-paths   # $HOME/nome utente in engine.aar e negli APK: avviso (debug), errore (release o CHECK_PATHS_STRICT=1,
                   #   che esige anche la presenza di engine.aar, app-debug.apk e app-release-unsigned.apk)
                   #   eccezioni per stringa esatta e utente, motivate, in scripts/check-paths.allow (APK debug e release;
                   #   mai per $HOME, stringhe con / o AAR; ADR-025)
make test-scripts  # autotest di check-paths (anche UTF-16LE) su archivi sintetici (identità finta, es. utente `runner`
                   #   della CI) e di check-wrapper (jar alterato o mancante, gradle-wrapper.properties sbagliato)
make ci            # test-scripts, check-wrapper, test-geodata, geodata, test-engine, engine, check-16k, test-android,
                   #   check-schemas, apk, apk-release, poi check-paths strict. Stessi passi in locale e in CI (il job `ci` di
                   #   .github/workflows/ci.yml esegue solo questo; `geodata-mirror`, solo push su main, esegue solo
                   #   data/fetch-geodata.sh, senza ripristinare cache, e pubblica il mirror con comandi gh scritti
                   #   nel workflow, ADR-048)
make check-schemas # dopo una build: android/core/data/schemas come nel commit (o in stage), 1.json versionato;
                   #   in make ci dopo test-android (ADR-074)
make check-wrapper # SHA-256 di android/gradle/wrapper/gradle-wrapper.jar e righe distributionUrl/distributionSha256Sum di
                   #   gradle-wrapper.properties = valori fissati nel Makefile per Gradle 9.6.0 (ADR-053); prerequisito
                   #   di test-android, apk, apk-release. Aggiornare Gradle = aggiornare GRADLE_VERSION,
                   #   GRADLE_WRAPPER_SHA256 e GRADLE_DIST_SHA256, verificati su services.gradle.org
make lint-workflows  # actionlint v1.7.12 con shellcheck v0.11.0 sui blocchi run: (in .tools/bin); non fa parte di make ci
cd engine && go test -run=^$ -fuzz=FuzzParseConfig -fuzztime=30s ./internal/engine   # fuzzing della config
cd engine && go test -run='^$' -bench=BenchmarkTCPForward -benchtime=3s ./internal/stack  # throughput TCP in memoria (riferimento in docs/plans/M0.md §P5)

# Variabili sovrascrivibili (default tra parentesi). Il Makefile non legge ~/.bashrc.d:
#   ANDROID_HOME ($HOME/Android/Sdk), NDK_VERSION (30.0.16248370, NDK in $ANDROID_HOME/ndk/<versione>),
#   JAVA17_HOME (JAVA_HOME_17_X64, poi ~/.local/jdks/jdk-17*, poi /usr/lib/jvm/*17*).
# `make engine` usa JAVA_HOME/PATH del JDK 17 solo per gomobile e fallisce se javac non è il 17.
make engine ANDROID_HOME=/opt/android-sdk JAVA17_HOME=/opt/jdk-17
# In CI (ubuntu-26.04) ANDROID_HOME arriva dall'ambiente dell'immagine (/usr/local/lib/android/sdk),
# JAVA_HOME_17_X64 da setup-java; l'ANDROID_NDK_HOME dell'immagine (altro NDK) viene ignorato.
# Riprodurre in locale le condizioni della CI:
#   env -u JAVA17_HOME JAVA_HOME_17_X64=<jdk17> ANDROID_HOME=<sdk> make ci

# Dataset (DB-IP Lite country + ASN, Natural Earth 1:50m): `make geodata` in sviluppo e dentro `make ci` (ADR-048)
make geodata                       # data/geodata.lock -> cache data/cache/sha256/<sha>/ -> mirror (release geodata-<mese DB-IP>
                                   #   del repository; GEODATA_MIRROR=<base https>, vuota = nessun mirror) -> URL del lock
                                   #   -> android/app/src/main/assets/geo/; SHA-256 del lock verificato per ogni sorgente
                                   #   (mirror diverso: avviso e sorgente successiva), tutto o niente, exit != 0 su mismatch
make geodata-update MONTH=2026-12  # (invariato) scarica sempre da DB-IP, mai dal mirror
make geodata-check                 # controllo mensile (ADR-050): mese DB-IP del lock = mese UTC corrente, HEAD su ogni URL;
                                   #   in CI .github/workflows/geodata-check.yml il 3 del mese (solo run rosso); non in make ci
make test-geodata  # autotest offline di fetch-geodata.sh (mirror incluso) e check-geodata-age.sh (GEODATA_TODAY),
                   #   server locale su 127.0.0.1, file sintetici; in make ci
# `make ci` (e `make apk` dopo `make geodata`) include i DB negli asset (APK debug ~+10,8 MB, release ~+10,5 MB);
# senza asset la build locale funziona uguale.
make lint-scripts  # shellcheck v0.11.0 (SHA-256 fissato, in .tools/bin) su data/*.sh e scripts/*.sh; non fa parte di make ci
# PeeringDB non si usa: l'AUP vieta la ridistribuzione senza approvazione (ADR-031).

# Android (Gradle con JAVA_HOME=$JAVA17_HOME come in CI; moduli con jvmToolchain(17))
make test-android  # ./gradlew testDebugUnitTest lint ktlintCheck (serve engine.aar: `make engine`)
make apk           # make engine, poi :app:assembleDebug -> android/app/build/outputs/apk/debug/app-debug.apk
make apk-release   # make engine, poi :app:assembleRelease -> .../apk/release/app-release-unsigned.apk
                   #   senza signingConfig né R8 (ADR-023); fallisce se l'APK risulta firmato.
                   #   Si distribuisce solo quello della CI (artifact `app-release-unsigned`, 14 giorni)
make install       # adb install -r dell'APK debug (ANDROID_SERIAL per scegliere il device)
make test-android GRADLE_FLAGS=--offline            # flag extra per Gradle
cd android && ./gradlew ktlintFormat                # corregge lo stile Kotlin (.editorconfig)
# Convention plugin in android/build-logic (included build): hopwatch.android.{application,library,compose,room} (ADR-058).
# `./gradlew ktlintCheck` controlla anche build-logic. Schema Room esportato in android/core/data/schemas/ (versionato).
# Test strumentale della VPN (fuori da make ci, serve un emulatore; docs/TESTING.md)
python3 -m http.server 8765 --bind 127.0.0.1            # sull'host: 10.0.2.2:8765 dall'emulatore
cd android && ./gradlew connectedDebugAndroidTest       # -Pandroid.testInstrumentationRunnerArguments.hostHttpPort=<porta>
                                                        #   disinstalla l'app alla fine
adb shell dumpsys activity service dev.hopwatch/.vpn.HopVpnService   # stato + contatori del motore (niente IP)
# Dipendenze nuove o aggiornate: rigenerare i checksum (gradle/verification-metadata.xml) solo su main con
make deps-checksums  # Gradle home vuota in /var/tmp/hopwatch-gradle-home (700, fa da lock: una alla volta),
                     #   --write-verification-metadata sha256 --rerun-tasks su help testDebugUnitTest lint ktlintCheck
                     #   assembleDebug assembleRelease assembleDebugAndroidTest; cancellata appena Gradle esce
# Lanciando ./gradlew a mano con un JDK diverso dal 17, Gradle trova il toolchain 17 da
# JAVA17_HOME o JAVA_HOME_17_X64 (gradle.properties); non lo scarica mai.
```

---

## Gotcha tecnici (leggili prima di scrivere codice di rete)

- **gVisor da Go module**: usare il branch `go` (`go get gvisor.dev/gvisor@go`). Il branch master non è un modulo Go compilabile.
- **Guardia del dial** (ADR-028, ADR-047, ADR-054): fuori da `internal/upstream` niente socket, risoluzioni, syscall di rete (anche con numero non verificabile), processi figli, cgo, `//go:linkname` o file `.s`/`.syso`. Ogni regola nuova va con una controprova in `engine/internal/upstream/testdata/nodial/`.
- **Loop di routing**: ogni socket in uscita creato dal motore va **protetto** con `VpnService.protect(fd)` tramite callback verso Kotlin. Lo stesso vale per il socket UDP di wireguard-go e per le sonde.
- **Attribuzione all'app**: `ConnectivityManager.getConnectionOwnerUid()` (API 29+) è chiamabile **solo dalla VPN attiva**. Usa la 5-tupla vista dall'app (IP/porta sorgente nel TUN). Mettere in cache il risultato per flusso.
- **DNS**: le query passano da `netd`, quindi l'UID non è affidabile sui pacchetti UDP/53. Attribuire i nomi tramite cache IP→nome e correlazione con il flusso successivo.
- **Private DNS (DoT)** in modalità "nome host" nasconde le query: si vede solo l'SNI del resolver. Rilevarlo e spiegarlo all'utente.
- **ECH** (Encrypted Client Hello) nasconde l'SNI: ripiegare sulla cache DNS.
- **SNI senza bloccare**: aprire subito la connessione upstream e leggere il ClientHello mentre si inoltrano i dati. Mai aspettare il primo byte del client (protocolli in cui parla prima il server).
- **QUIC**: l'SNI sta nell'Initial cifrato con chiavi derivate dal DCID (RFC 9001), decifrabile senza segreti.
- **Una VPN per profilo**: ogni profilo utente Android ha la sua VPN. L'app va installata e avviata in ciascun profilo da monitorare.
- **Connectivity check di GrapheneOS**: sono l'unica connessione di default dell'OS che **non** passa dalla VPN. Non le vedremo mai; dirlo nella UI.
- **Traceroute senza root**: UDP con `IP_TTL` crescente e `IP_RECVERR` + `MSG_ERRQUEUE` (come `tracepath`). Da validare sul Pixel.
- **Foreground service**: con target ≥ 34 va dichiarato il tipo: `systemExempted` (ammesso per le app VPN; verificato su emulatore API 37, `types=0x00000400`; l'avvio da always-on al boot va verificato sul Pixel).
- **Lint `ForegroundServicePermission` su `systemExempted`**: falso positivo per le app VPN (soppresso con `tools:ignore` motivato nel manifest). Il sistema accetta l'app op `ACTIVATE_VPN`; non aggiungere permessi di sveglie esatte.
- **Android 17, rete locale** (ADR-033): con targetSdk 37 i socket upstream (UID di HopWatch) verso la LAN richiedono `ACCESS_LOCAL_NETWORK`; senza, il TCP va in timeout e l'UDP dà `EPERM`, per tutte le app dietro la VPN.
- **DNS senza `addDnsServer`** (ADR-034): le query non entrano nel TUN (`netd` usa la rete sottostante). Per vedere o intercettare il DNS serve il DNS fittizio; con l'upstream WireGuard senza DNS fittizio il DNS uscirebbe fuori dal tunnel.
- **Builder**: mai `setBlocking` (il motore mette `O_NONBLOCK`); fd passato con `detachFd()`, lo chiude sempre il motore.
- **KSP e checksum Gradle**: un modulo con `hopwatch.android.room` senza sorgenti Kotlin salta `kspDebugKotlin` senza risolvere il classpath di KSP; `--write-verification-metadata` non registra quelle voci e `make ci` (cache di configurazione attiva) fallisce la verifica. Prima di rigenerare `verification-metadata.xml` ogni modulo Room deve avere almeno un file `.kt`.
- **`build-logic` e `gradle.properties`**: le proprietà di `android/gradle.properties` non valgono per l'included build; quelle del toolchain sono ripetute in `android/build-logic/gradle.properties`.
- **`/tmp` è tmpfs** sulla macchina di sviluppo (in P0b la sua RAM non è bastata, exit 137): le cartelle temporanee pesanti stanno su disco in `/var/tmp/hopwatch-*` (`SCRATCH_ROOT`), percorsi senza `$HOME` né nome utente, permessi 700. `ENGINE_STAGE` di default `/var/tmp/hopwatch-build/engine`; ogni worktree in parallelo usa il suo (`ENGINE_STAGE=/var/tmp/hopwatch-build-<passo>/engine`). I worktree in parallelo condividono la normale Gradle home dell'utente (i lock li gestisce Gradle); una Gradle home vuota (≈ 1,4 GB) serve solo per i checksum, con `make deps-checksums`: una alla volta, cancellata subito dopo.
- **gomobile**: supporta solo tipi semplici. Per gli eventi passare `[]byte` (protobuf o JSON) a batch, non struct o slice.
- **Lock di DB-IP a fine mese** (ADR-048, ADR-050): DB-IP tiene online solo il mese corrente e il precedente. Il 3 di ogni mese `geodata-check.yml` fallisce finché il lock non passa al mese nuovo (`make geodata-update MONTH=AAAA-MM`, con il confronto dello SHA1); dopo la fine del mese seguente la CI con la cache vuota scarica solo dal mirror `geodata-<mese>`. Un workflow pianificato di un repository pubblico si disattiva dopo 60 giorni senza attività: riattivarlo dalla scheda Actions.

---

## Funzionalità e documentazione

Prima di implementare una funzionalità **leggi la sua scheda** in `docs/features/`. Se il design cambia, **aggiorna la scheda e `docs/DECISIONS.md`** nello stesso commit.

| # | Funzionalità | Scheda |
|---|---|---|
| 01 | Cattura, attribuzione all'app, DNS/SNI/QUIC, export PCAP | `docs/features/01-cattura-e-attribuzione.md` |
| 02 | GeoIP, ASN, verifica di plausibilità con la velocità della luce | `docs/features/02-geo-e-plausibilita.md` |
| 03 | **Mappa del mondo**: destinazioni, archi, hop, IXP, timeline | `docs/features/03-mappa-mondo-e-hop.md` |
| 04 | Rilevatore di IP esposto nelle chiamate (WhatsApp/Telegram/Signal) | `docs/features/04-ip-esposto-chiamate.md` |
| 05 | Comportamento normale per app e anomalie | `docs/features/05-baseline-anomalie.md` |
| 06 | Diff dei domini dopo gli aggiornamenti delle app | `docs/features/06-diff-aggiornamenti.md` |
| 07 | Aziende, tracker e giurisdizioni | `docs/features/07-aziende-tracker-giurisdizioni.md` |
| 08 | Correlazione permessi↔traffico (Shizuku) | `docs/features/08-correlazione-permessi.md` |
| 09 | "Cosa vede l'operatore": inferenza dai metadati | `docs/features/09-vista-operatore.md` |
| 10 | Upstream WireGuard | `docs/features/10-upstream-wireguard.md` |
| 11 | Snapshot di riferimento ("telefono pulito") e confronto | `docs/features/11-snapshot-riferimento.md` |
| 12 | MITM opzionale (disattivato di default) | `docs/features/12-mitm-opzionale.md` |
| — | Integrazione GrapheneOS | `docs/GRAPHENEOS.md` |

Altri documenti: `docs/PRD.md` (visione e requisiti), `docs/ARCHITECTURE.md`, `docs/ENGINE_API.md`, `docs/DATA_MODEL.md`, `docs/ROADMAP.md`, `docs/THREAT_MODEL.md`, `docs/TESTING.md`, `docs/DATA_SOURCES.md`, `docs/DECISIONS.md`.

---

## Agenti (`.claude/agents/`)

| Agente | Quando usarlo |
|---|---|
| `architect` | pianificare una funzionalità che tocca Go e Kotlin, cambiare API o schema, scrivere ADR |
| `go-engine` | tutto in `engine/`: netstack, forwarder, DNS/SNI/QUIC, flussi, sonde, WireGuard, API gomobile |
| `android-app` | tutto in `android/` tranne la mappa: VpnService, servizi, Room, Compose, profili, Shizuku |
| `geo-map` | GeoIP/ASN/IXP, plausibilità RTT, traceroute lato dati, **mappa MapLibre** |
| `traffic-intel` | rilevatori e analisi: chiamate, comportamento normale e anomalie, diff aggiornamenti, aziende e tracker, vista operatore |
| `privacy-reviewer` | **revisione obbligatoria** prima di chiudere ogni milestone o PR che tocca rete, permessi, storage o dipendenze |
| `test-engineer` | test Go/Kotlin, fixture PCAP, verifica con Wireshark, prestazioni e batteria |

Flusso tipico: `architect` (piano) → `go-engine` / `android-app` / `geo-map` / `traffic-intel` (implementazione) → `test-engineer` → `privacy-reviewer`.

---

## Procedura per i passi paralleli

Quando il piano di una milestone apre più passi indipendenti, la sessione principale li affida ad agenti in background. Proprietà dei file e ordine dei passi stanno nel piano (`docs/plans/M<N>.md`, §6.1 in M1).

**Agenti (uno per passo)**
- Lanciati in background con `isolation: "worktree"` (worktree in `.claude/worktrees/agent-<id>`, ignorato da git), sul branch `m<N>/p<X>` (per esempio `m1/p4`, l'agente lo rinomina con `git branch -m` come primo passo). Il worktree parte da **`origin/main`**, non dal `main` locale: prima di lanciare gli agenti fare push di `main` (o far eseguire all'agente `git merge --ff-only <commit>` come primo passo); ogni target che compila il motore riceve `ENGINE_STAGE=/var/tmp/hopwatch-build-p<X>/engine` (copie separate, su disco). Gradle home dell'utente condivisa: mai `make deps-checksums` fuori da `main`, mai `./gradlew --stop` né kill di processi Gradle/Java (ferma i daemon di tutte le sessioni; se serve, `--no-daemon` sul singolo comando). Log e file temporanei in `/var/tmp/hopwatch-build-p<X>/`, non nella scratchpad della sessione (condivisa tra gli agenti).
- Non toccano `docs/plans/`, `docs/DECISIONS.md` e `CLAUDE.md`. Le proposte di ADR e di aggiornamento di §13 vanno nel resoconto finale come testo pronto da incollare, **senza numero** (lo assegna la sessione principale al merge). Lo stesso vale per i testi degli altri documenti che il piano riserva alla sessione principale (in M1: `ENGINE_API.md`, `DATA_MODEL.md`, `DATA_SOURCES.md`, schede, `THREAT_MODEL.md`, `GRAPHENEOS.md`).
- `Makefile`, `.github/workflows/*` e `.gitignore` si modificano solo se necessario, con modifiche piccole ed elencate nel resoconto.
- Prima di finire: `make ci` verde nel worktree (con il proprio `ENGINE_STAGE`), commit sul branch (Conventional Commits, inglese, senza trailer). Niente push, niente merge.

**Sessione principale (resta su `main`)**
1. Le revisioni previste dal piano per il passo (`privacy-reviewer`, `test-engineer`, `geo-map`, …) si fanno sul branch, **prima del merge**; le correzioni dei finding bloccanti si committano sul branch.
2. Merge squash uno alla volta, nell'ordine che dà meno conflitti; il branch successivo si ribasa su `main` con `make ci` verde nel suo worktree.
3. ADR solo in coda a `docs/DECISIONS.md`, con Edit (mai riscrivere il file), con il prossimo numero libero; dopo ogni modifica si verifica la sequenza:
   `grep -o '^## ADR-[0-9]\+' docs/DECISIONS.md | awk -F- '$2+0 != NR {print "fuori sequenza: " $0; exit 1}'`
4. `make ci` verde su `main`, push, CI di GitHub verde (`gh run watch <id> --exit-status`).
5. Pulizia: `git worktree remove <percorso>`, `git branch -D m<N>/p<X>`, `rm -rf /var/tmp/hopwatch-build-p<X>`.
6. §13 del piano aggiornata (stato, ADR assegnate, finding aperti, prossimo passo).
7. Mai scrivere nel passaggio di consegne che la CI è verde prima di averne letto l'esito (`gh run watch` o `gh run view`).

---

## Convenzioni

- **Lingua**: `README.md` e ogni nuova documentazione rivolta all'esterno sono in **inglese**. `docs/`, `CLAUDE.md` e `.claude/agents/` sono versionati e possono restare in italiano (ADR-021). Solo `.claude/settings.local.json` resta fuori dal repository. Stringhe UI in **italiano** (`values/strings.xml`, predisporre `values-en`). Identificatori, commenti nel codice e commit in **inglese**.
- **Go**: `gofmt`, `go vet`, errori con wrapping (`fmt.Errorf("...: %w", err)`), niente `panic` nel percorso dei pacchetti, `context` per la cancellazione. Il package `mobile/` contiene solo glue: la logica sta in `internal/`.
- **Kotlin**: ktlint, architettura UDF (ViewModel + `StateFlow` + Compose), niente logica nei composable.
- **Commit**: messaggi **brevi**, sempre in **inglese**, Conventional Commits (`feat(engine): ...`, `fix(map): ...`). **Mai** trailer `Co-Authored-By` né altre attribuzioni a Claude, nemmeno nelle PR.
- **Licenze**: il progetto sarà GPL-3.0 (compatibile con riuso/ispirazione da PCAPdroid/NetGuard). **Non copiare codice** da progetti con licenza incompatibile. Attribuzioni dei dataset in `docs/DATA_SOURCES.md` e nella schermata "Informazioni".

## Definition of Done

- [ ] Test unitari per la logica nuova (Go e/o Kotlin), CI verde.
- [ ] Verificato su Pixel/GrapheneOS reale o, in mancanza, emulatore API 34+, annotando cosa non è stato verificato.
- [ ] Scheda funzionalità aggiornata, voce in `docs/DECISIONS.md` se c'è stata una scelta di design.
- [ ] `privacy-reviewer` eseguito, nessun finding bloccante aperto.
- [ ] Stringhe UI in `strings.xml`, nessun testo hardcoded.
