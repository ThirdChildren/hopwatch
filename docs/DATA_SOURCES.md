# Fonti dati e licenze

Tutti i dataset sono **locali**. Il download avviene solo con `make geodata` (sviluppo) o su azione esplicita dell'utente nell'app (aggiornamento). Ogni attribuzione compare nella schermata "Informazioni" e, dove serve, sulla mappa.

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
- **Mesi passati di DB-IP** (verificato il 2026-11-27): sono scaricabili solo il mese corrente e il precedente (`2026-11` e `2026-10` rispondono 200; `2026-09` e i mesi precedenti 404). Un lock più vecchio di un mese non funziona più su un clone pulito: lo script lo segnala con il 404 e suggerisce `make geodata-update MONTH=YYYY-MM`. Chi ha già la cache continua a lavorare. La CI non scarica i dataset e l'APK non li richiede.
- **Checksum di DB-IP** (verificato il 2026-11-27): MD5 e SHA1 pubblicati sulla pagina di download si riferiscono al file `.mmdb` **decompresso**, non al `.gz`. Esempio, country 2026-11: SHA1 del `.mmdb` `09eea8433fe3eed71984fd6aac9d8ab3d9ca51f0` (come sulla pagina), SHA1 del `.gz` `bc35bee16095041f66f10e62f05a024ef40f9211`. `make geodata-update` stampa quindi lo SHA1 del `.mmdb` decompresso, da confrontare con la pagina, poi lo SHA1 e lo SHA-256 del `.gz` (quest'ultimo va nel lock). Cerca anche lo SHA1 nella pagina di DB-IP come controllo in più ("found on …" oppure "NOT found on …"). Riscrive solo le righe DB-IP, solo dopo un `y` esplicito; senza terminale non riscrive nulla. I file scaricati entrano in cache, così il `make geodata` successivo non li riscarica. La pagina sta sullo stesso dominio dei file: il confronto protegge da download corrotti o sbagliati, non da una compromissione di DB-IP.
- **Accettazione della licenza**: la pagina di DB-IP chiede di accettare i termini ("I agree with the licensing terms") prima del download. Lo script usa l'URL diretto: chi esegue `make geodata` accetta la licenza CC BY 4.0 di DB-IP.
- **Peso nell'APK** (misurato il 2026-11-27): gli asset vengono compressi nell'APK (deflate; country 4,3 MB, ASN 5,3 MB, GeoJSON 1,0–1,2 MB). `app-debug.apk` passa da 53.315.040 a 64.132.275 byte (+10,8 MB), `app-release-unsigned.apk` da 45.475.065 a 56.001.320 byte (+10,5 MB). Un asset compresso non si può mappare in memoria: in M1 il lettore MMDB dovrà copiarlo in `filesDir` al primo avvio oppure si dichiara `noCompress` per `mmdb` (APK più grande di circa 8,5 MB). Scelta da fare in M1.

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

## Componenti software (verificato in P8, 2026-11-28)

Ricavato da `GOOS=android GOARCH=arm64 go list -deps ./mobile/...` (ciò che finisce in `libgojni.so`) e da `./gradlew :app:dependencies --configuration releaseRuntimeClasspath` (identica a quella debug, 106 moduli). `go list -m all` elenca anche moduli del `go.mod` di gVisor (cloud.google.com/go, opentelemetry, grpc, k8s) che **non** sono linkati. Note di rilascio dell'APK della CI: senza `make geodata` i dataset non sono inclusi.

| Componente | Licenza | Dove |
|---|---|---|
| Go stdlib (toolchain 1.27.4) | BSD-3 | runtime (`.so`) |
| gvisor.dev/gvisor (branch `go`) | Apache-2.0 (`pkg/sync`: BSD-3, derivato da Go) | runtime |
| github.com/google/btree v1.1.2 | Apache-2.0 | runtime |
| golang.org/x/sys, x/exp, x/time | BSD-3 | runtime |
| golang.org/x/mobile | BSD-3 | runtime (glue `bind`/`seq`, classi Java dell'aar) e build (gomobile) |
| golang.org/x/tools, x/mod, x/sync | BSD-3 | solo build (gomobile) |
| golang.org/x/net | BSD-3 | nel grafo dei moduli, non linkato |
| go.uber.org/goleak v1.3.0 | MIT | solo test |
| AndroidX (activity, annotation, arch.core, autofill, collection, Compose BOM 2026.11.01, concurrent-futures, core, customview-poolingcontainer, emoji2, graphics-path, graphics-shapes, interpolator, lifecycle, navigationevent, profileinstaller, savedstate, startup, tracing, versionedparcelable, window) | Apache-2.0 | runtime |
| Kotlin stdlib, kotlinx.coroutines, kotlinx.serialization | Apache-2.0 | runtime |
| org.jetbrains:annotations, org.jspecify:jspecify | Apache-2.0 | runtime |
| com.google.guava:listenablefuture 1.0 | Apache-2.0 | runtime (solo l'interfaccia, nessun GMS né rete) |
| junit 4.13.2 (hamcrest BSD-3) | EPL-1.0 | solo test, non distribuito |
| kotlinx-coroutines-test, app.cash.turbine, androidx.test:runner | Apache-2.0 | solo test |
| AGP, Gradle, ktlint | Apache-2.0 / MIT | solo build |
