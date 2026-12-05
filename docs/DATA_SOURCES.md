# Fonti dati e licenze

Tutti i dataset sono **locali**. Il download avviene solo con `make geodata` (sviluppo e, da M1, CI: ADR-048); l'app non scarica dataset (l'import da file su azione dell'utente arriva in M2). Ogni attribuzione compare nella schermata "Informazioni" e, dove serve, sulla mappa.

| Dataset | Uso | Licenza | Attribuzione | Aggiornamento | Nell'APK? |
|---|---|---|---|---|---|
| DB-IP **IP to Country Lite** (MMDB) | paese dell'IP | CC BY 4.0 | "IP Geolocation by DB-IP" con link a https://db-ip.com, più licenza e link (testo esatto in [Attribuzioni](#attribuzioni-testo-per-la-schermata-informazioni)) | mensile | sì (novembre 2026: 4,2 MB compresso, 8,5 MB decompresso) |
| DB-IP **IP to ASN Lite** (MMDB) | ASN + organizzazione | CC BY 4.0 | come sopra | mensile | sì (novembre 2026: 5,2 MB compresso, 9,6 MB decompresso) |
| DB-IP **IP to City Lite** (MMDB) | città + coordinate | CC BY 4.0 | come sopra | mensile | **no**: download opzionale (novembre 2026: circa 60 MB compresso, 121 MB decompresso) |
| **PeeringDB** (`ix`, `ixpfx`) | riconoscimento IXP negli hop | **non aperta**: [Acceptable Use Policy](https://www.peeringdb.com/aup), riproduzione solo per scopi operativi approvati, nessuna cessione in blocco senza approvazione (vedi [PeeringDB](#peeringdb-licenza-e-conseguenze)) | "Data from PeeringDB" (da concordare con PeeringDB) | trimestrale | **no, salvo approvazione di PeeringDB**; non usato in M0 |
| **Natural Earth** Admin 0 Countries 1:50m | basemap offline | pubblico dominio | non richiesta; per cortesia "Made with Natural Earth." | raro | sì: in M0 il GeoJSON originale (v5.1.2, 3,1 MB), semplificato in M2 |
| Liste tracker (da scegliere: DuckDuckGo Tracker Radar, Disconnect, …) | classificazione tracker | **verificare** (alcune sono CC BY-NC-SA o GPL) | secondo la licenza | trimestrale | sì, se compatibile |
| Tabella aziende ASN→gruppo | "chi ha saputo che eri online" | curata a mano nel progetto | — | manuale | sì |
| Tabella `voip_apps` | rilevatore chiamate | curata a mano | — | manuale | sì |
| Tabella `grapheneos_domains` | etichetta del traffico di sistema | curata da https://grapheneos.org/faq#default-connections | link alla fonte | a ogni release maggiore dell'OS | sì |
| Lista paesi UE/SEE e decisioni di adeguatezza UE | giurisdizioni | fonte ufficiale UE (Commissione europea) | link | annuale o a cambiamento | sì |
| Tile vettoriali online (es. OpenFreeMap / OpenStreetMap) | basemap dettagliata | ODbL (dati OSM) + termini del servizio | "© OpenStreetMap contributors" | — | no, opt-in |

## Note
- MaxMind GeoLite2 **non** viene incluso: richiede un account e ha restrizioni sulla ridistribuzione. L'utente può caricare un proprio file MMDB compatibile da "Impostazioni → Dataset" (`LoadGeoDB`).
- Prima di includere una lista tracker, verificarne la licenza e annotarla qui con il link.
- Gli script in `data/` devono verificare i checksum quando disponibili.
- Da M0 (ADR-018): `data/geodata.lock` fissa URL e SHA-256 di ogni file. DB-IP pubblica MD5/SHA1 sulla pagina di download (https://db-ip.com/db/download/ip-to-country-lite), da confrontare a ogni aggiornamento del lock (`make geodata-update`). Natural Earth non pubblica checksum: si usa il tag `v5.1.2` di `nvkelso/natural-earth-vector`, fissato con il suo commit, con SHA-256 registrato al primo download.
- Se gli asset `geo/` sono presenti, l'APK li contiene: l'attribuzione DB-IP deve comparire nella schermata "Informazioni" già da M0.

## `make geodata` (M0, passo P4)

- **File**: `data/geodata.lock` (versionato), `data/fetch-geodata.sh` (POSIX sh; richiede `curl`, `sha256sum`, `sha1sum`, `gzip`), `data/test-fetch.sh` (autotest offline, `make test-geodata`, dentro `make ci`). I database **non** si versionano: `data/cache/`, `android/app/src/main/assets/geo/`, `*.mmdb` e `*.mmdb.gz` sono in `.gitignore`.
- **Formato del lock**: una riga per file, `name url sha256 dest`; righe vuote e commenti `#` ammessi. `sha256` è quello del file **scaricato** (per un `.gz`, del file compresso). `dest` è relativo alla radice del repository e deve essere un file in `android/app/src/main/assets/geo/`; un `.gz` viene decompresso lì. Solo URL `https` (anche per i redirect); `curl -q` ignora `~/.curlrc`.
- **Contenuto** (novembre 2026):

  | Download | Asset | SHA-256 del download |
  |---|---|---|
  | `dbip-country-lite-2026-11.mmdb.gz` | `geo/dbip-country-lite.mmdb` | `75fe4300…cf9758` |
  | `dbip-asn-lite-2026-11.mmdb.gz` | `geo/dbip-asn-lite.mmdb` | `36a8c451…6fc0f928` |
  | `ne_50m_admin_0_countries.geojson` (Natural Earth v5.1.2, commit `f1890d9f152c896d250a77557a5751a93d494776`, path `geojson/ne_50m_admin_0_countries.geojson`, 242 feature) | `geo/ne_50m_admin_0_countries.geojson` | `3e458fc0…a2b7fdeb` |

  I nomi negli asset sono stabili (senza mese): il rilascio si legge dai metadati MMDB (`build_epoch`).
- **Cache per checksum**: `data/cache/sha256/<sha256>/<name>`. Un file in cache si usa solo se il suo SHA-256 coincide con il lock (`sha256sum -c`), altrimenti si riscarica. Un download che non corrisponde al lock viene scartato e non entra in cache.
- **Tutto o niente**: se un file non si scarica, non corrisponde o non si decomprime, lo script esce con codice ≠ 0 e lascia gli asset come sono. La cartella `assets/geo/` è generata: viene ricostruita a parte e sostituita per intero.
- **Mesi passati di DB-IP** (verificato il 2026-11-27): sono scaricabili solo il mese corrente e il precedente (`2026-11` e `2026-10` rispondono 200; `2026-09` e i mesi precedenti 404). Un lock più vecchio di un mese non funziona più su un clone pulito: lo script lo segnala con il 404 e suggerisce `make geodata-update MONTH=YYYY-MM`. Chi ha già la cache continua a lavorare. Da P11 di M1 la CI li scarica (`make ci`), prima dalla cache e dal mirror e solo poi da DB-IP (sezione successiva, ADR-048): un lock scaduto continua a funzionare finché esiste la release `geodata-<mese>`.
- **Checksum di DB-IP** (verificato il 2026-11-27): MD5 e SHA1 pubblicati sulla pagina di download si riferiscono al file `.mmdb` **decompresso**, non al `.gz`. Esempio, country 2026-11: SHA1 del `.mmdb` `09eea8433fe3eed71984fd6aac9d8ab3d9ca51f0` (come sulla pagina), SHA1 del `.gz` `bc35bee16095041f66f10e62f05a024ef40f9211`. `make geodata-update` stampa quindi lo SHA1 del `.mmdb` decompresso, da confrontare con la pagina, poi lo SHA1 e lo SHA-256 del `.gz` (quest'ultimo va nel lock). Cerca anche lo SHA1 nella pagina di DB-IP come controllo in più ("found on …" oppure "NOT found on …"). Riscrive solo le righe DB-IP, solo dopo un `y` esplicito; senza terminale non riscrive nulla. I file scaricati entrano in cache, così il `make geodata` successivo non li riscarica. La pagina sta sullo stesso dominio dei file: il confronto protegge da download corrotti o sbagliati, non da una compromissione di DB-IP.
- **Accettazione della licenza**: la pagina di DB-IP chiede di accettare i termini ("I agree with the licensing terms") prima del download. Lo script usa l'URL diretto: chi esegue `make geodata` accetta la licenza CC BY 4.0 di DB-IP.
- **Peso nell'APK** (misurato il 2026-11-27): gli asset vengono compressi nell'APK (deflate; country 4,3 MB, ASN 5,3 MB, GeoJSON 1,0–1,2 MB). `app-debug.apk` passa da 53.315.040 a 64.132.275 byte (+10,8 MB), `app-release-unsigned.apk` da 45.475.065 a 56.001.320 byte (+10,5 MB). Un asset compresso non si può mappare in memoria: in M1 l'app copia gli `.mmdb` in `noBackupFilesDir/geo/` al primo avvio e il motore li mappa da lì (ADR-043; niente `noCompress`, l'APK non cresce).

## Dataset nella release e mirror (M1, ADR-048, P11)

- `make ci` esegue `make geodata` subito dopo l'autotest dei dataset: gli APK della CI contengono country, ASN e il GeoJSON (release +10,5 MB). In CI `data/cache/` si conserva con `actions/cache` (chiave `geodata-<hash del lock>`, salvata solo se il job `ci` passa).
- **Sorgenti** (`data/fetch-geodata.sh`, per ogni riga del lock): cache `data/cache/sha256/<sha256>/<name>` → mirror `https://github.com/ThirdChildren/hopwatch/releases/download/geodata-<AAAA-MM>/<name>` (`AAAA-MM` = mese delle righe DB-IP del lock; base sovrascrivibile con `GEODATA_MIRROR`, solo `https`, vuota = nessun mirror; GitHub reindirizza su un host `https` di `githubusercontent.com`, ammesso) → URL del lock. Lo SHA-256 del lock si verifica per ogni sorgente. Mirror 404 (nessuna release per quel mese): si passa in silenzio all'origine; mirror con SHA-256 diverso o non raggiungibile: avviso e origine; righe DB-IP con mesi diversi: mirror non usato (avviso). `make geodata-update` scarica sempre da DB-IP.
- **Mirror**: su ogni push su `main`, dopo il job `ci` verde, il job `geodata-mirror` di `ci.yml` (l'unico con `contents: write`) esegue solo `data/fetch-geodata.sh`, senza ripristinare la cache della CI (riscarica dal mirror o, al primo run di un lock, dalle origini, sempre con la verifica SHA-256), e poi, con comandi `gh` scritti nel workflow, crea la release **`geodata-AAAA-MM`** se manca (come prerelease, mai "latest", tag sul commit del push) e carica solo gli asset mancanti: i file del lock byte per byte come scaricati (`.gz` di DB-IP, GeoJSON di Natural Earth), `SHA256SUMS` e `ATTRIBUTION.txt`. Un asset già presente si scarica e si confronta per SHA-256: se differisce il job fallisce. Mai `--clobber`, mai cancellazioni.
- **`ATTRIBUTION.txt`** (ripetuto nel testo della release, con gli SHA-256 e il commit della pubblicazione): "IP Geolocation by DB-IP" (https://db-ip.com); database DB-IP Lite di DB-IP.com con licenza CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/), file non modificati e forniti senza garanzie; "Made with Natural Earth" (https://www.naturalearthdata.com), pubblico dominio. Il contenuto dipende solo dal lock, così un secondo push dello stesso lock non cambia nulla. La ridistribuzione è ammessa da CC BY 4.0 con l'attribuzione.
- **Limite**: un tag per mese DB-IP e nessuna sovrascrittura. Se nello stesso mese cambia un'altra riga del lock (per esempio Natural Earth) o DB-IP ripubblica il file del mese con un contenuto diverso, il job `geodata-mirror` fallisce: si decide a mano (di solito si aspetta il mese successivo). Le release `geodata-*` non si cancellano.
- **Controllo mensile** (ADR-050): `geodata-check.yml` (il 3 di ogni mese alle 06:17 UTC, più `workflow_dispatch`) esegue `data/check-geodata-age.sh` (anche `make geodata-check`): fallisce se il mese DB-IP del lock non è il mese UTC corrente (precedente: "nuovo mese disponibile"; più vecchio: "lock scaduto"; successivo: lock o orologio sbagliati), se una `HEAD` sugli URL del lock non riesce (404 o altro) o se il lock è malformato. L'aggiornamento resta `make geodata-update` con conferma umana.

## PeeringDB: licenza e conseguenze

Verificato il 2026-11-27 su https://www.peeringdb.com/aup. Il testo dice: *"Except for Internet operational purposes approved by PeeringDB, no part of the PeeringDB data may be reproduced, stored in a retrieval system, or transmitted, in any form or by any means, electronic, mechanical, recording, or otherwise, without prior permission of PeeringDB on behalf of the copyright holders"* e *"The PeeringDB data may not be passed on in bulk to any other person or organization unless approved by PeeringDB"*. Il download completo è consentito solo per *"Internet operational issues"*, cioè troubleshooting di rete, segnalazione di abusi, ricerca e analisi di Internet; sono esclusi liste di marketing, mappature demografiche e qualsiasi applicazione commerciale. È vietato anche l'uso per pubblicità mirata. Il codice di PeeringDB è BSD-2-Clause, ma la licenza riguarda il software, non i dati.

Conseguenze per HopWatch:
- **In M0 PeeringDB non serve** e non viene scaricato.
- **Un trie derivato da `ixpfx` dentro l'APK** riproduce e ridistribuisce in blocco i dati: serve un'**approvazione scritta di PeeringDB**, chiesta con la descrizione dello scopo (riconoscere gli IXP nei traceroute dell'utente, cioè troubleshooting di rete, uso non commerciale). Senza approvazione non si include.
- **Alternativa senza ridistribuzione**: l'app scarica `ix` e `ixpfx` dall'API pubblica di PeeringDB **sul telefono, su azione esplicita dell'utente** (come l'aggiornamento GeoIP), e costruisce il trie in locale. È una connessione in più che rivela a PeeringDB l'uso dell'app; con l'upstream WireGuard attivo deve passare nel tunnel (regola d'oro 4). Anche in questo caso va verificato con PeeringDB che l'uso rientri negli scopi operativi.
- **Alternative da valutare in M3**: dataset IXP con licenza aperta (per esempio IXP-DB di Euro-IX o la directory IXP di PCH; licenze **da verificare**), oppure una tabella curata a mano con i prefissi di peering degli IXP principali, italiani compresi (MIX, NaMeX, TOP-IX, VSIX), presi dalle pagine pubbliche degli IXP.
- L'attribuzione "Data from PeeringDB" va concordata con PeeringDB insieme all'approvazione.

## Attribuzioni: testo per la schermata "Informazioni"

CC BY 4.0 (sezione 3(a)) chiede: l'identificazione dell'autore nel modo indicato dal licenziante, un riferimento alla licenza con il suo link, un riferimento all'esclusione delle garanzie e l'indicazione delle eventuali modifiche. DB-IP indica la forma: *"IP Geolocation by DB-IP"* con link a https://db-ip.com (snippet della pagina di download: `<a href='https://db-ip.com'>IP Geolocation by DB-IP</a>`). Testo da mostrare (stringhe in `values/strings.xml` e `values-en/strings.xml`):

- **"IP Geolocation by DB-IP"**, con link a https://db-ip.com. Testo fisso, uguale in tutte le lingue (`translatable="false"`).
- it: "Database IP to Country Lite e IP to ASN Lite di DB-IP.com, con licenza Creative Commons Attribution 4.0 International (CC BY 4.0). Se inclusi in questa build, i file sono senza modifiche, solo decompressi, e sono forniti così come sono, senza garanzie." con link a https://creativecommons.org/licenses/by/4.0/
- en: "IP to Country Lite and IP to ASN Lite databases by DB-IP.com, licensed under Creative Commons Attribution 4.0 International (CC BY 4.0). If included in this build, the files are unmodified, only decompressed, and are provided as is, without warranties." con link a https://creativecommons.org/licenses/by/4.0/
- Facoltativo, quando il lettore MMDB esiste (M1): il rilascio (mese) letto dai metadati del file.
- **Natural Earth**: "Made with Natural Earth." con link a https://www.naturalearthdata.com. Non richiesto (pubblico dominio), si mostra per cortesia. it: "Confini dei paesi: Natural Earth, pubblico dominio." / en: "Country borders: Natural Earth, public domain."
- Se in futuro i dati DB-IP vengono trasformati (sottoinsiemi, conversione di formato), la frase "senza modifiche" va sostituita con la descrizione della modifica (CC BY 4.0, 3(a)(1)(B)).

## Componenti previsti in M1 (da verificare al merge di ogni passo)

Dal piano `docs/plans/M1.md` §3; diventano righe della tabella sotto quando entrano davvero nel build (le righe Go si verificano anche con `engine/linked-packages.txt`, ADR-047).

| Componente | Versione prevista | Licenza | Dove | Passo |
|---|---|---|---|---|
| `androidx.room3:room3-runtime`, `room3-compiler` (KSP), `room3-paging`, plugin `androidx.room3` | 3.0.3 (dichiarati in P0b) | Apache-2.0 | runtime (`:core:data`, nell'APK da P8a) e build | P0b |
| `androidx.room3:room3-testing` | 3.0.3 (dichiarato in P0b) | Apache-2.0 | solo test | P0b |
| `androidx.sqlite:sqlite-framework` (SQLite di sistema, nessuna `.so`) | 2.7.1 (quella richiesta da Room 3.0.3) | Apache-2.0 | runtime (nell'APK da P8a) | P0b |
| `androidx.sqlite:sqlite-bundled-jvm` (SQLite per i test JVM dei DAO; mai nell'APK) | 2.7.1 (dichiarato in P0b) | Apache-2.0 (SQLite pubblico dominio) | solo test | P0b |
| KSP (`com.google.devtools.ksp`) | 2.3.14 | Apache-2.0 | solo build | P0b |
| `androidx.paging:paging-common`, `paging-compose`, `paging-testing` (test); **non** `paging-runtime` (porta RecyclerView e LiveData, ADR-057) | 3.5.3 (dichiarati in P0b) | Apache-2.0 | runtime (feature, nell'APK da P9a) e test | P0b |
| `golang.org/x/net/dns/dnsmessage` (linkato da P5a; il modulo prima non era nel `go.sum`) | v0.63.0 (tag del 2026-11-17, commit `e573c118f8a9`) | BSD-3 | runtime (`.so`) | P5a ✅ |
| Public Suffix List (`public_suffix_list.dat`, Mozilla, sezioni ICANN e PRIVATE, intestazione MPL conservata) | commit `6337af6d6145cc2cc6fb0c4b85bd51c56ce552fd` di `publicsuffix/list` (2026-12-05), SHA-256 `2cdbffb9b19f1839aee821fda8762d00aae96184158ccbc0609bb73a4efdf531`, 349 575 byte; da `https://raw.githubusercontent.com/publicsuffix/list/<commit>/public_suffix_list.dat`, aggiornamento manuale con il confronto dello SHA-256 | MPL-2.0 (file separato, compatibile con GPL-3.0) | risorsa di `:core:model` (`core/model/src/main/resources/publicsuffix/`), raggruppamento per eTLD+1 degli snapshot; da citare in "Informazioni" | P10a |

Nessun componente nuovo per il DoT (ADR-051): `crypto/tls` e `crypto/x509` sono della libreria standard di Go.

**Servizi esterni raggiunti dall'app** (solo per conto delle altre app, regola d'oro 1): il resolver DoT scelto dall'utente per inoltrare le query DNS (ADR-051), default **Quad9** (`dns.quad9.net`, https://quad9.net, con il filtro dei domini malevoli), alternative **Quad9 senza filtro** (`dns10.quad9.net`) e **Cloudflare** (`one.one.one.one`, https://1.1.1.1) o uno personalizzato; con "DNS della rete" i DNS della rete sottostante. Nessun altro servizio.

## Componenti software (verificato in P8, 2026-11-28)

Ricavato da `engine/linked-packages.txt` (`make engine-deps-update`: `go list -deps` per android arm64, arm e amd64 di `./mobile` e della glue `golang.org/x/mobile/bind/seq`, cioè ciò che finisce in `libgojni.so`; `make test-engine` fallisce se cambia, ADR-055) e da `./gradlew :app:dependencies --configuration releaseRuntimeClasspath` (identica a quella debug, 106 moduli). `go list -m all` elenca anche moduli del `go.mod` di gVisor (cloud.google.com/go, opentelemetry, grpc, k8s) che **non** sono linkati. Note di rilascio dell'APK della CI: senza `make geodata` i dataset non sono inclusi.

| Componente | Licenza | Dove |
|---|---|---|
| Go stdlib (toolchain 1.27.4) | BSD-3 | runtime (`.so`) |
| gvisor.dev/gvisor (branch `go`) | Apache-2.0 (`pkg/sync`: BSD-3, derivato da Go) | runtime |
| github.com/google/btree v1.1.2 | Apache-2.0 | runtime |
| github.com/oschwald/maxminddb-golang/v2 v2.9.1 (package radice e `internal/decoder`, `maxminddbtag`, `mmdberrors`; da P6) | ISC (avviso completo nella schermata Informazioni) | runtime (`.so`) |
| golang.org/x/sys, x/exp, x/time | BSD-3 | runtime |
| golang.org/x/mobile | BSD-3 | runtime (glue `bind`/`seq`, classi Java dell'aar) e build (gomobile) |
| golang.org/x/tools, x/mod, x/sync | BSD-3 | solo build (gomobile) |
| golang.org/x/net | BSD-3 ("Copyright 2009 The Go Authors", `LICENSE` verificato) | runtime: solo `dns/dnsmessage` (due file, importa solo `errors` e `slices`); le dipendenze del suo `go.mod` (x/crypto, x/sys, x/term, x/text) non sono linkate |
| go.uber.org/goleak v1.3.0 | MIT | solo test |
| github.com/maxmind/mmdbwriter v1.2.0, go4.org/netipx (indiretta) | Apache-2.0 OR MIT (doppia licenza) / BSD-3 | solo test (fixture sintetiche, `internal/testutil/mmdbfix`) |
| github.com/stretchr/testify v1.12.1, go.yaml.in/yaml/v3 v3.0.5 | MIT / MIT e Apache-2.0 | solo in `go.sum` (grafo dei moduli), né linkati né importati |
| AndroidX (activity, annotation, arch.core, autofill, collection, Compose BOM 2026.11.01, concurrent-futures, core, customview-poolingcontainer, emoji2, graphics-path, graphics-shapes, interpolator, lifecycle, navigationevent, profileinstaller, savedstate, startup, tracing, versionedparcelable, window) | Apache-2.0 | runtime |
| Kotlin stdlib, kotlinx.coroutines, kotlinx.serialization | Apache-2.0 | runtime |
| org.jetbrains:annotations, org.jspecify:jspecify | Apache-2.0 | runtime |
| com.google.guava:listenablefuture 1.0 | Apache-2.0 | runtime (solo l'interfaccia, nessun GMS né rete) |
| junit 4.13.2 (hamcrest BSD-3) | EPL-1.0 | solo test, non distribuito |
| kotlinx-coroutines-test, app.cash.turbine, androidx.test:runner | Apache-2.0 | solo test |
| AGP, Gradle, ktlint, KSP 2.3.14, plugin `androidx.room3` 3.0.3, `kotlin-dsl` (Kotlin 2.3.21 incorporato in Gradle 9.6, solo per `build-logic`); dipendenze del compilatore di Room (`room3-compiler-processing`, KotlinPoet 2.0.0, auto-common 1.2.1, Guava 33.2.1, `java-diff-utils` 4.12, `sqlite-jdbc` 3.50.3.0: Apache-2.0; `checker-qual` 3.42.0: MIT), mai nell'APK | Apache-2.0 / MIT | solo build |
