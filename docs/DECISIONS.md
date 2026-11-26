# Decisioni architetturali (ADR)

Formato: contesto → decisione → alternative → conseguenze. Aggiungi le nuove voci in fondo, non riscrivere le vecchie: se una decisione cambia, aggiungi una nuova ADR che la sostituisce.

---

## ADR-001 — APK Android, non web app
**Contesto**: serve vedere il traffico di tutte le app. **Decisione**: app Android nativa con `VpnService`. **Alternative**: web app (impossibile, un browser non vede il traffico di altre app); iOS (API limitate). **Conseguenze**: distribuzione via sideload, Obtainium o un repository F-Droid personale.

## ADR-002 — Motore di rete in Go con gVisor netstack
**Contesto**: `VpnService` consegna pacchetti IP grezzi; serve uno stack TCP/IP userspace. **Decisione**: Go + gVisor netstack, collegato via gomobile. **Alternative**: Rust (smoltcp + boringtun): meno GC e più efficiente, ma integrazione e maturità dei pezzi richiesti meno immediate; C (zdtun/nDPI come PCAPdroid): più rischioso sulla memoria; Kotlin puro: troppo lento e complesso. **Conseguenze**: aar di qualche MB in più, GC da tenere sotto controllo con pool di buffer; si può riconsiderare Rust dopo il profiling.

## ADR-003 — wireguard-go per l'upstream
**Contesto**: Android permette una sola VPN attiva. **Decisione**: client WireGuard integrato (wireguard-go con `tun/netstack`). **Alternative**: chiedere all'utente di scegliere tra monitor e VPN (cattiva esperienza); SOCKS (non standard per i provider). **Conseguenze**: gestione delle chiavi (Keystore) e policy delle sonde con upstream attivo.

## ADR-004 — MapLibre e basemap offline
**Decisione**: MapLibre Native con confini Natural Earth offline; tile online solo opt-in. **Alternative**: Google Maps (richiede Play Services, invia dati a Google), osmdroid (raster, meno flessibile per archi e cluster). **Conseguenze**: mappa essenziale offline; lo stile più ricco richiede l'opt-in.

## ADR-005 — DB-IP Lite come GeoIP
**Decisione**: DB-IP Lite (CC BY 4.0) in formato MMDB; country + ASN inclusi nell'APK, city scaricabile. **Alternative**: MaxMind GeoLite2 (richiede un account e ha vincoli di licenza sulla ridistribuzione); servizi online (fuga di dati). **Conseguenze**: attribuzione obbligatoria; aggiornamento mensile manuale.

## ADR-006 — Nessun MITM di default
**Contesto**: proposta di un MITM locale per leggere i pacchetti. **Decisione**: la VPN locale resta la base; il MITM è un modulo opzionale (M9) disattivato di default. **Motivi**: le app Android 7+ non si fidano delle CA utente; la CA di sistema richiede il root (incompatibile con GrapheneOS); WhatsApp usa Noise + pinning + E2E; una CA installata è un rischio. **Conseguenze**: il valore del prodotto è nei metadati.

## ADR-007 — minSdk 29
**Decisione**: Android 10+. **Motivo**: `getConnectionOwnerUid`, `isAlwaysOn`/`isLockdownEnabled`, `setMetered`. **Conseguenze**: nessun parsing di `/proc/net` (che sulle versioni recenti è comunque bloccato).

## ADR-008 — Posizione "di casa" senza GPS
**Decisione**: impostazione manuale o derivata dal GeoIP del proprio IP pubblico. **Motivo**: un monitor di privacy non deve chiedere la posizione. **Conseguenze**: la plausibilità ha la precisione della città, sufficiente per la verifica con la velocità della luce.

## ADR-009 — Regole spiegabili prima del ML
**Decisione**: anomalie e rilevatori con statistiche semplici e soglie documentate. **Motivo**: avvisi comprensibili, testabili, pochi falsi positivi. **Conseguenze**: rivalutare il ML on-device solo per la "vista operatore" (F09).

## ADR-010 — Eventi JSON a batch tra Go e Kotlin
**Decisione**: un solo callback `OnEvents([]byte)` ogni ~500 ms, payload JSON. **Alternative**: un callback per evento (overhead JNI), protobuf (più efficiente ma più complesso). **Conseguenze**: passare a protobuf se il profiling lo richiede (nuova ADR).

## ADR-011 — Foreground service di tipo `systemExempted` per `HopVpnService`
**Contesto**: con target ≥ 34 ogni foreground service deve dichiarare un tipo; serve una notifica persistente e l'avvio anche da "VPN sempre attiva". **Decisione**: `android:foregroundServiceType="systemExempted"` + `FOREGROUND_SERVICE_SYSTEM_EXEMPTED`. La documentazione ufficiale ammette questo tipo per le "VPN apps (configured using Settings > Network & Internet > VPN)" (https://developer.android.com/develop/background-work/services/fgs/service-types, verificato il 2026-11-26). Il servizio si avvia con `startService()` e chiama `startForeground` solo dopo il consenso (`prepare() == null`), dentro un `try/catch`. **Alternative**: `specialUse` (funziona, ma richiede la proprietà `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, pensata per la revisione del Play Store, che qui non c'è); nessun foreground service (niente notifica propria, a rischio con le restrizioni in background). **Conseguenze**: prima del consenso il tipo non è utilizzabile; se il sistema rifiuta `startForeground`, il `VpnService` continua come servizio legato dal sistema. Da validare sul Pixel l'avvio da always-on dopo il riavvio.

## ADR-012 — Forwarder TCP "dial-first"
**Contesto**: `ARCHITECTURE.md` descriveva l'handshake con l'app completato localmente prima di aprire l'upstream. Così un upstream irraggiungibile (tipicamente IPv6 su una rete solo IPv4) si presenta all'app come una connessione riuscita e poi resettata, e Happy Eyeballs non ripiega in fretta. **Decisione**: nel forwarder di gVisor si apre prima la connessione upstream (socket protetto); solo se riesce si chiama `CreateEndpoint`, altrimenti si risponde con RST (`Complete(true)`). Timeout del connect 30 s. **Alternative**: handshake locale e poi dial (più semplice, ma maschera gli errori e falsa il tempo di connect visto dall'app). **Conseguenze**: il SYN dell'app resta in attesa per la durata del dial (limitato da `maxInFlight`); il tempo di connect dell'app include il vero RTT; l'RTT passivo (M2) si misura sullo stesso dial.

## ADR-013 — DNS pass-through in M0, senza DNS fittizio
**Contesto**: in M0 il motore non analizza il traffico; il DNS fittizio `10.111.222.2` richiede inoltro e scoperta dei resolver della rete sottostante. **Decisione**: in M0 il Builder non chiama `addDnsServer`. Per la reference "If none is set, the DNS servers of the default network will be used" (https://developer.android.com/reference/android/net/VpnService.Builder): le query passano nel TUN come normale traffico UDP/TCP (53, 853 per DoT) e vengono inoltrate. **Alternative**: DNS fittizio subito, con inoltro ai DNS da `LinkProperties` (è il lavoro di M1). **Conseguenze**: zero codice DNS in M0 e comportamento uguale a quello senza VPN, Private DNS incluso. Il DNS fittizio arriva in M1 con l'intercettazione (nuova ADR se cambia il design di `ENGINE_API.md`). Fallback, se sul Pixel la risoluzione non funziona: anticipare il DNS fittizio.

## ADR-014 — HopWatch non si esclude dalla propria VPN
**Contesto**: un'app VPN può uscire dal proprio tunnel con `addDisallowedApplication(self)` oppure proteggendo i singoli socket. **Decisione**: nessuna esclusione dell'app; escono dal tunnel solo i socket del motore, con `protect()` chiamato prima di `connect()`. **Alternative**: escludere l'app (protezione dai loop "gratis", ma il traffico proprio dell'app, ad esempio l'aggiornamento GeoIP, uscirebbe fuori dal futuro upstream WireGuard violando la regola d'oro 4, e con "Blocca connessioni senza VPN" le app escluse perdono la rete). **Conseguenze**: tutto il traffico non del motore dell'app stessa compare nel monitor ed è soggetto all'upstream; il rischio di loop si gestisce con un unico punto di dial nel motore, abort se `Protect` fallisce e un test dedicato.

## ADR-015 — Documentazione solo locale, artefatti committati in inglese (sostituita da ADR-021)
**Contesto**: regola decisa dall'utente prima dell'inizializzazione del repository. **Decisione**: `.gitignore` esclude `docs/`, `CLAUDE.md` e `.claude/` (restano locali, in italiano). Tutto ciò che si committa (codice, commenti, README, messaggi di commit, eventuale documentazione pubblica) è in inglese e non rimanda a `docs/`. Il contratto dell'API gomobile è duplicato nei doc comment di `engine/mobile`. Commit brevi in inglese (Conventional Commits), senza trailer `Co-Authored-By` né attribuzioni a Claude. Le stringhe UI restano in italiano in `values/strings.xml` con `values-en`. **Alternative**: documentazione versionata (più tracciabile, ma l'utente vuole tenerla privata). **Conseguenze**: la regola "aggiorna scheda e ADR nello stesso commit" diventa "aggiorna scheda e ADR nella stessa modifica locale"; `CLAUDE.md` va allineato dall'utente.

## ADR-016 — CI sottile sopra il Makefile, senza servizi di terze parti
**Decisione**: un solo comando `make ci` (test Go, build dell'aar, test e lint Android, APK, controllo dell'allineamento a 16 KB). Il workflow (`.github/workflows/ci.yml`, sintassi compatibile anche con Forgejo Actions) chiama solo target `make`, usa solo action ufficiali GitHub/Gradle pinnate per SHA, `permissions: contents: read`, nessun segreto, nessuna build scan, nessun servizio di coverage o cache esterna. I test strumentali restano locali in M0. **Alternative**: logica nel YAML (lega all'hosting); servizi esterni di CI/coverage (inutili e non necessari). **Conseguenze**: la CI si riproduce in locale; la scelta dell'hosting resta aperta.

## ADR-017 — Toolchain pinnata
**Decisione** (verificato il 2026-11-26): Go 1.27.4 (`toolchain` in `go.mod`), gVisor dal branch `go` (pseudo-versione in `go.mod`), `gomobile`/`gobind` alla stessa versione di `golang.org/x/mobile` in `go.mod` e installati in `.tools/bin`, NDK r30 `30.0.16248370`, AGP 9.5.1, Gradle 9.6.0 (con `distributionSha256Sum`), JDK 17, Kotlin 2.4.x (Kotlin integrato di AGP 9), compileSdk/targetSdk 37, minSdk 29. `gomobile bind` con `-androidapi 29 -javapkg dev.hopwatch.engine -trimpath` e `CGO_LDFLAGS=-Wl,-z,max-page-size=16384`. Dipendenze Gradle con `verification-metadata.xml` (SHA-256). **Alternative**: versioni flottanti (build non riproducibili, rischio supply chain). **Conseguenze**: aggiornamenti espliciti e annotati; la pseudo-versione di gVisor deve restare compatibile con `golang.zx2c4.com/wireguard/tun/netstack` (spike in M0 prima di fissarla). **Esito dello spike (P1, 2026-11-26)**: fissati gVisor `v0.0.0-20261126195700-26a23e1b54ab` (branch `go`) e `golang.org/x/mobile v0.0.0-20261117202452-47699113848a` (gomobile/gobind come direttive `tool` in `go.mod`). `golang.zx2c4.com/wireguard v0.0.0-20261024220952-b3bc704ef0ee` richiede gVisor `20250503011706-39ed1f5ac29c`; con la nostra pseudo-versione `tun/netstack` compila (linux/amd64, android/arm64) e un `CreateNetTUN` + `NewDevice` gira. Nessun cambio di decisione. Il `go.mod` di gVisor impone `go 1.27.3` come direttiva minima (`toolchain go1.27.4` invariato).

## ADR-018 — Dataset scaricati con lockfile SHA-256
**Decisione**: `data/geodata.lock` contiene URL e SHA-256 di ogni file (DB-IP Country Lite e ASN Lite in MMDB, Natural Earth Admin 0 1:50m); `make geodata` scarica in `data/cache/`, verifica, decomprime e copia in `android/app/src/main/assets/geo/` (ignorata da git). DB-IP pubblica MD5/SHA1 sulla pagina di download: `make geodata-update` li mostra per il confronto prima di scrivere il nuovo SHA-256. Natural Earth non pubblica checksum: si fissa un tag immutabile (trust on first use). **Alternative**: committare i DB (vietato); nessuna verifica. **Conseguenze**: build dei dataset riproducibile; se DB-IP rimuove il mese fissato serve `make geodata-update`; la CI non scarica dataset in M0.

## ADR-019 — UDP: un socket upstream per associazione 5-tupla
**Decisione**: in M0 ogni associazione UDP (5-tupla) ha il suo socket upstream "connected" e protetto, con timeout di inattività 60 s (10 s per la porta 53) e un limite di 4096 associazioni. **Alternative**: un socket upstream per porta sorgente dell'app (mappatura indipendente dalla destinazione, migliore per le chiamate P2P, ma richiede di uscire dal modello di `udp.NewForwarder`). **Conseguenze**: dal lato della rete il comportamento somiglia a un NAT simmetrico; le chiamate P2P possono ripiegare sui relay. Da rivalutare in M4 (scheda 04).

## ADR-020 — Scelte dell'utente per M0 (hosting, licenza, test, firma, nomi)
**Contesto**: punti aperti del piano di M0 (`docs/plans/M0.md` §12), decisi dall'utente il 2026-11-26. **Decisione**:
1. **Hosting e CI**: repository GitHub privato. Il workflow GitHub Actions esegue **solo** `make ci`. Il riferimento è `make ci` in locale: CI e locale fanno esattamente le stesse cose (il workflow si limita a preparare la toolchain: checkout, Go, JDK, NDK). Completa ADR-016.
2. **Licenza**: GPL-3.0-or-later; `LICENSE` (testo GPL-3.0) nel primo commit.
3. **Account di test**: non servono in M0. Punto aperto per M4: Telegram collegato all'account esistente dell'utente, WhatsApp come dispositivo collegato; per le chiamate serve un secondo account.
4. **Throughput** (criterio A6): sotto il 50% della velocità senza VPN è **bloccante**; sotto l'80% si apre una issue per M1.
5. **Termux** da F-Droid sul Pixel per le misure: ammesso.
6. **Firma**: APK debug per tutta M0. La chiave di release la crea l'utente in P8, **fuori dal repository**; Claude e gli agenti non la leggono e non ne conoscono la password (la firma di release legge i segreti da variabili d'ambiente o da un file fuori dal repository).
7. **Nomi**: module path Go `github.com/<UTENTE>/hopwatch/engine` (il segnaposto `<UTENTE>` lo sostituisce l'utente alla creazione del repository GitHub); package Java dell'aar `dev.hopwatch.engine` (`-javapkg`); `applicationId` `dev.hopwatch`.

**Alternative**: Codeberg/Forgejo, solo CI locale, GPL-3.0-only, chiave di release già in M0, module path `dev.hopwatch/engine`. **Conseguenze**: il workflow non contiene logica propria; finché `<UTENTE>` non è sostituito, `go.mod` usa il segnaposto letterale (funziona in locale perché il modulo non viene mai scaricato); P8 include la creazione della chiave da parte dell'utente.

## ADR-021 — Documentazione versionata nel repository (sostituisce ADR-015)
**Contesto**: ADR-015 escludeva `docs/`, `CLAUDE.md` e `.claude/` da git; l'utente ha cambiato idea prima del primo commit. **Decisione**: `docs/`, `CLAUDE.md`, `.claude/agents/` e `.claude/settings.json` sono versionati; resta escluso solo `.claude/settings.local.json`. La documentazione interna può restare in italiano; `README.md`, codice, commenti e messaggi di commit sono in inglese; le stringhe UI restano in italiano in `values/strings.xml` con `values-en`. Restano valide da ADR-015: commit brevi in inglese (Conventional Commits), **mai** trailer `Co-Authored-By` né attribuzioni a Claude. **Alternative**: ADR-015 (documentazione solo locale). **Conseguenze**: torna valida la regola "scheda + ADR aggiornate nello stesso commit"; il README può linkare `docs/`; i doc comment di `engine/mobile` restano consigliati ma non sono più l'unica copia del contratto.

## ADR-022 — Repository GitHub pubblico e module path definitivo (modifica ADR-020 punti 1 e 7)
**Contesto**: ADR-020 prevedeva un repository privato e un segnaposto `<UTENTE>` nel module path. Il 2026-11-26 l'utente ha chiesto di creare il repository **pubblico**. **Decisione**: repository `github.com/ThirdChildren/hopwatch`, pubblico; module path Go `github.com/ThirdChildren/hopwatch/engine`. Il resto di ADR-020 resta valido (il workflow esegue solo `make ci`, GPL-3.0-or-later, firma, nomi Java/Android). Commit con l'email noreply di GitHub (`git config` locale del repository), per non pubblicare l'indirizzo personale. **Alternative**: repository privato (ADR-020). **Conseguenze**: tutto ciò che si committa è pubblico, documentazione interna compresa. Il `privacy-reviewer` verifica che nei commit non finiscano dati personali, catture o chiavi. Le GitHub Actions sono gratuite per i repository pubblici.
