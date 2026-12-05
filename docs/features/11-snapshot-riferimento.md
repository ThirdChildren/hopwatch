# 11 — Snapshot di riferimento ("telefono pulito")

**Milestone**: M1 (registrazione, export, import, confronto base) · **Agenti**: android-app, traffic-intel · **Decisioni**: ADR-044 (retention), ADR-045 (contesto), ADR-046 (formato v1), ADR-051 (DNS durante la registrazione)

## Obiettivo
Registrare oggi il comportamento del telefono **senza SIM, senza social e senza Google**, per confrontarlo con quello di domani (SIM, WhatsApp, Telegram, profilo nuovo). Il confronto è possibile solo se il riferimento esiste *prima*.

## Comportamento
- **Registrazione guidata** ("Inizia registrazione"): nome, durata consigliata 7 giorni (minimo 24 ore). Crea una riga `reference_snapshots` con `status = recording`; da quel momento la retention non cancella i flussi e le query DNS del periodo `[fromTs, toTs)` (ADR-044, ADR-084): fuori dal periodo vale il limite d'età, così una registrazione mai creata non blocca la retention dopo la sua fine prevista. Una sola registrazione alla volta; "Interrompi senza creare" la cancella. Durate in release 1, 3, 7 (default) o 14 giorni; nelle build di debug anche "5 minuti" e "Crea ora" dopo 2 minuti. La schermata mostra giorni trascorsi, copertura della VPN (dalle `sessions`), dimensione del DB e spazio libero (avviso sotto 1 GB). A fine periodo una sola notifica (canale `snapshot`, `VISIBILITY_PRIVATE`; controllata al primo flush dopo la scadenza, nessun timer, una volta sola anche dopo un riavvio, cancellata quando non c'è più una registrazione) invita a creare lo snapshot; "Crea ora" è disponibile dopo 24 h. Il periodo dello snapshot termina a min(adesso, fine prevista); prima dell'aggregazione si fa il flush dell'ingestor e si completa la geo.
- **Prima di iniziare** (procedura di partenza, `docs/plans/M1.md` §8.2): "VPN sempre attiva" e "Blocca connessioni senza VPN" per HopWatch; Private DNS di Android su **"Automatico" o "Disattivato"** (con "Nome host" le query sono cifrate prima di HopWatch e il riferimento non conterrebbe i nomi chiesti); "Intercetta DNS" attivo con il DoT di HopWatch (ADR-051); **"Accesso all'utilizzo" concesso** (scelta dell'utente del 2026-11-29: il riferimento distingue il traffico in primo piano da quello in background), verificando che i flussi nuovi abbiano `appForeground`; spazio libero ≥ 2 GB; retention ≥ 30 giorni; build di release (mai quella di debug) e nessun aggiornamento di HopWatch durante la registrazione.
- **Snapshot**: un aggregato, senza flussi grezzi (formato sotto), salvato in `reference_snapshots.json` con `status = complete`. I flussi senza geo si completano con `LookupGeo` alla creazione.
- **Export** in JSON (`hopwatch-snapshot-v1`) solo via SAF (`CreateDocument`), su azione dell'utente, dopo un dialogo che dice cosa contiene e cosa no e che rivela abitudini. Nome proposto `hopwatch-snapshot-<nome>.json`. Nessun export automatico.
- **Import** via SAF (`OpenDocument`) nello stesso o in un altro profilo o dispositivo: file non fidato, al massimo 20 MiB, controlli prima del parsing (annidamento ≤ 32, ≤ 2 000 000 token, `format` di primo livello che inizia con `hopwatch-snapshot-v1`), validazione di tipi e intervalli, chiavi duplicate rifiutate, caratteri di controllo e di formato (Cc, Cf) tolti dai testi; salvato in forma canonica con `status = imported` (ADR-085).
- **Elimina tutti i dati** (Impostazioni, finding 42): con la VPN ferma svuota tutte le tabelle, snapshot e registrazione compresi, poi compatta il file (`VACUUM`); le impostazioni restano (ADR-078, aggiornamento del 2026-12-05).
- **Confronto** tra lo snapshot e un periodo corrente (aggregato al volo con lo stesso algoritmo) o un altro snapshot:
  - app nuove e app sparite;
  - per app: domini (eTLD+1), paesi e ASN aggiunti o rimossi; variazione dei volumi; aziende dalla M6;
  - "traffico di sistema" prima e dopo (es. SUPL dell'operatore dopo la SIM);
  - soglia minima configurabile per ignorare i domini visti una sola volta (rumore).

## Formato `hopwatch-snapshot-v1` (ADR-046, ADR-083) — congelato al merge di P10a (2026-12-05)
```json
{
  "format": "hopwatch-snapshot-v1",
  "name": "Pixel pulito - dic 2026",
  "createdTs": 1765000000000,
  "period": {"from": 1764400000000, "to": 1765000000000},
  "coverage": {"vpnActiveMs": 595000000, "periodMs": 600000000, "sessions": 3,
               "flows": 3120, "flowsPublic": 3050, "flowsNoGeo": 0},
  "os": {"name": "GrapheneOS", "release": "17", "sdk": 37, "build": "2026111801", "securityPatch": "2026-11-05"},
  "producer": {"app": "0.2.0", "engine": "engine/0.2.0+api.2", "geo": {"country": "2026-11", "asn": "2026-11"}},
  "userId": 0,
  "apps": [
    {"package": "app.vanadium.browser", "label": "Vanadium", "system": true,
     "versions": [{"code": 1, "name": "..."}],
     "flows": 812, "up": 1200000, "down": 54000000,
     "flowsNoDomain": 3, "flowsFailed": 40, "flowsEch": 700, "flowsFrontOnly": 1,
     "foreground": {"flows": 700, "up": 1100000, "down": 50000000},
     "background": {"flows": 100, "up": 90000, "down": 3000000},
     "domains": {"grapheneos.org": {"flows": 20, "up": 1200, "down": 54000, "flowsFailed": 0,
                 "screenOff": {"flows": 2, "up": 100, "down": 400},
                 "uncertainFlows": 15, "uncertainConfirmedFlows": 14, "outerDns": {"example.net": 1},
                 "dnsFlows": 2, "hosts": {"grapheneos.org": 5, "releases.grapheneos.org": 15}, "hostsOmitted": 0}},
     "echFronts": {"cloudflare-ech.com": {"flows": 1, "up": 100, "down": 200}},
     "asns": {"64500": {"org": "Example Org", "flows": 20, "up": 1200, "down": 54000}},
     "countries": {"CA": {"flows": 20, "up": 1200, "down": 54000}},
     "hourly": {"screenOn": {"flows": ["...24 valori"], "up": ["..."], "down": ["..."]},
                "screenOff": {"flows": ["..."], "up": ["..."], "down": ["..."]}}}
  ],
  "system": [ {"name": "android.uid.system:1000", "...": "stessa struttura di apps, chiave name invece di package"} ]
}
```

JSON UTF-8 (all'import un BOM iniziale si accetta), con codifica canonica: chiavi in ordine, voci ordinate per chiave, ASN in ordine numerico, `hosts` e `versions` ordinati; campi a valore di default omessi tranne `format`. Timestamp in ms epoch UTC; contatori interi (byte e numeri di flussi), mai frazioni: il confronto deve vedere anche le variazioni di volume.

**Periodo.** `period.from`/`period.to` semiaperto `[from, to)`: entrano i flussi **iniziati** nel periodo, con tutti i loro byte fino alla creazione dello snapshot (anche oltre `to` se lo snapshot si crea dopo); i flussi iniziati prima di `from` sono esclusi anche se restano attivi. `coverage`: `periodMs` = `to − from`, `vpnActiveMs` (somma delle `sessions` dentro il periodo), `sessions`, `flows`, `flowsPublic` (flussi verso indirizzi pubblici), `flowsNoGeo` (flussi pubblici ancora senza paese o ASN dopo il completamento con `LookupGeo`). Le letture dell'aggregatore avvengono in una sola transazione di lettura dopo il completamento del GeoIP (totali, nomi e ore coerenti).

**Sistema.** `os.name` (`GrapheneOS` se `app.grapheneos.apps` è un'app di sistema, euristica da verificare sul Pixel; altrimenti `Android`), `release`, `sdk`, `securityPatch`; `os.build` **solo** su GrapheneOS (altrove può contenere il codice del modello). `producer.app`, `producer.engine`, `producer.geo` (mese `AAAA-MM` dei DB GeoIP; assente finché P7b non lo fornisce: requisito del gate G1). `userId` = numero del profilo.

**Voci, chiave unica per sezione.** `apps` = UID delle app (appId ≥ 10000), `system` = UID di sistema (appId < 10000) e `unknown` (UID -1); la sezione la decide l'UID. Chiave: `package` se l'UID ha un solo package; altrimenti `name`, stabile tra profili e dispositivi: nome di `getNameForUid` senza il suffisso `:<uid completo>` — per gli shared UID delle app solo il prefisso (l'appId cambia tra dispositivi), per quelli di sistema `<prefisso>:<appId>` (`android.uid.system:1000`, `android.uid.bluetooth:1002`); nessun nome utile → `uid:<appId>`; UID -1 → `unknown`. UID diversi con la stessa chiave (profili, reinstallazioni, appId riusato da un'app sconosciuta) si sommano in una voce; `label` (nella lingua del telefono) e `system` vengono dall'UID visto più di recente. La chiave è unica nella sua sezione; l'import rifiuta i duplicati.

**Per voce:** `versions[] {code, name?}` (viste nei flussi del periodo; nome assente per gli shared UID); `flows`/`up`/`down`; `flowsNoDomain` (nessun nome pubblicabile, vedi "Nomi"); `flowsFailed` (chiusi con `dial_failed`; un flusso aperto non è fallito; in un riferimento pulito anche i tentativi sono informazione); `flowsEch` (ClientHello con l'estensione ECH, vera o GREASE); `flowsFrontOnly` (parte di `flowsNoDomain`: flussi con il solo fronte ECH); `foreground`/`background` `{flows, up, down}` (totali dei flussi con l'app in primo piano o no; solo con "Accesso all'utilizzo", assenti se 0); `domains`; `echFronts` (nome completo del fronte → `{flows, up, down}`, dal campo `flows.echFront`, mai dalla tabella `ech_public_names`); `asns` (numero → `{org?, flows, up, down}`, `org` solo se coerente con l'ASN); `countries` (ISO 3166-1 alpha-2 → `{flows, up, down}`); `hourly.screenOn`/`screenOff` `{flows[24], up[24], down[24]}`.

**Per dominio (`domains[eTLD+1]`):** `flows`/`up`/`down`; `flowsFailed`; `screenOff` (volume con lo schermo spento all'apertura, assente se 0); `uncertainFlows` (nome dallo SNI esterno ECH, `domainSrc = sni_outer`); `uncertainConfirmedFlows` (di questi, quelli il cui nome dalla cache DNS ha lo stesso eTLD+1); `outerDns` (eTLD+1 del nome DNS dei flussi `sni_outer` quando è diverso → flussi); `dnsFlows` (nome solo dalla cache DNS); `hosts` (nome completo → flussi, i 100 più usati, a parità in ordine alfabetico); `hostsOmitted` (gli altri host, più quelli con un IPv4 nel nome, contati ma non scritti). I flussi "certi" di un dominio sono `flows − uncertainFlows + uncertainConfirmedFlows − dnsFlows`.

**Nomi.** Un nome entra nel file solo se è un nome DNS valido (mai un IP letterale), la destinazione è pubblica (stessi intervalli speciali del motore, `192.88.99.0/24` compreso), il TLD sta nella sezione ICANN della PSL e non è `arpa` (niente `.local`, `.lan`, `.internal`, `.home.arpa`, TLD sconosciuti) e il suo eTLD+1 non contiene un IPv4 incorporato (`\d{1,3}[-.]\d{1,3}[-.]\d{1,3}[-.]\d{1,3}` in un'etichetta). Gli host con un IPv4 nel nome (`ec2-…`, `….nip.io`, `….plex.direct`) contano in `hostsOmitted`, il loro eTLD+1 resta. Le stesse regole valgono per le chiavi di `domains`, `outerDns` ed `echFronts`; gli altri flussi contano in `flowsNoDomain`. Raggruppamento per **eTLD+1** con la Public Suffix List (sezioni ICANN **e** PRIVATE, commit `6337af6` del 2026-12-05, risorsa di `:core:model`): `user.github.io` è un gruppo a sé, un suffisso visto come host (`github.io`) è la chiave di se stesso; suffissi privati come `googleapis.com`, `cloudfront.net`, `akamaized.net` rendono `fcm.googleapis.com` un eTLD+1 a sé. Una chiave più grossolana (solo ICANN) si ricava dalla chiave stessa. Limiti: un IPv6 scritto dentro un nome (`2001-db8--1.example`) non si riconosce; un TLD delegato dopo il commit della PSL si tratta come locale (aggiornare la PSL con i dataset).

**Ore.** Fuso orario del telefono **al momento della creazione** (il fuso non entra nel file), applicato all'istante di inizio di ogni flusso a quarti d'ora (ogni offset in uso è multiplo di 15 minuti); ora locale 0–23: al passaggio all'ora legale l'ora 2 resta vuota, al ritorno conta due volte; i viaggi non si seguono. Un flusso lungo conta tutto nell'ora in cui è iniziato (approssimazione dichiarata).

**Mai nel file**: indirizzi IP (del dispositivo e di destinazione), porte, singoli flussi e i loro orari, singole query DNS, `dnsName` e `sniOuter` grezzi, la tabella `ech_public_names`, nomi della rete locale, Android ID, numero di serie, modello (salvo il caso di `os.build`, solo su GrapheneOS dove è pubblico), SSID e dati della rete, account del telefono.

**Compatibilità**: v1 resta sempre leggibile; `format` `v1` o `v1.x` accettato, i campi sconosciuti si ignorano (campi nuovi solo in aggiunta, senza cambiare versione); una versione maggiore più nuova (`hopwatch-snapshot-v2`) viene rifiutata con un messaggio; qualsiasi altro valore "non è uno snapshot". Alla creazione e all'import uno snapshot che non si potrebbe reimportare (oltre 20 MiB o oltre il limite dei token) non si salva. Aziende assenti in v1 (arrivano in M6 come campo in aggiunta). Il JSON salvato in `reference_snapshots.json` si legge a blocchi (ADR-085).

## Privacy
- Nessun IP del dispositivo o di destinazione, nessun payload, nessun flusso singolo: solo aggregati.
- Lo snapshot può comunque rivelare abitudini (orari, servizi usati), le app installate con il nome nella lingua del telefono, la build del sistema (solo GrapheneOS), nomi di account o di dispositivi dentro i nomi completi, operatore e zona tramite ASN e nodi CDN: il dialogo di export lo dice, insieme a cosa il file non contiene e al fatto che una cartella sincronizzata con il cloud lo fa uscire dal telefono. Gli snapshot non scadono. Non va mai nel repository (è un dato personale).
- Con "Accesso all'utilizzo" HopWatch legge quale app è in primo piano, ma salva solo `appForeground` per flusso, non una cronologia d'uso (ADR-045).

## Criteri di accettazione
- [ ] Export → import → confronto con se stesso = nessuna differenza.
- [ ] Il confronto tra due snapshot sintetici produce le aggiunte e rimozioni attese, in ordine stabile.
- [ ] Il formato è versionato e retrocompatibile in lettura; campi sconosciuti ignorati, versioni maggiori rifiutate; import oltre 20 MB rifiutato.
- [ ] Nessun IP nel JSON prodotto (test che cerca pattern IPv4/IPv6).
- [ ] Durante una registrazione attiva la retention non cancella dati del periodo `[fromTs, toTs)`.
