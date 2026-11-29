# 11 — Snapshot di riferimento ("telefono pulito")

**Milestone**: M1 (registrazione, export, import, confronto base) · **Agenti**: android-app, traffic-intel · **Decisioni**: ADR-044 (retention), ADR-045 (contesto), ADR-046 (formato v1), ADR-051 (DNS durante la registrazione)

## Obiettivo
Registrare oggi il comportamento del telefono **senza SIM, senza social e senza Google**, per confrontarlo con quello di domani (SIM, WhatsApp, Telegram, profilo nuovo). Il confronto è possibile solo se il riferimento esiste *prima*.

## Comportamento
- **Registrazione guidata** ("Inizia registrazione"): nome, durata consigliata 7 giorni (minimo 24 ore). Crea una riga `reference_snapshots` con `status = recording`; da quel momento la retention non cancella nulla del periodo (ADR-044). La schermata mostra giorni trascorsi, copertura della VPN (dalle `sessions`), dimensione del DB e spazio libero (avviso sotto 1 GB). A fine periodo una sola notifica (controllata al primo flush dopo la scadenza, nessun timer) invita a creare lo snapshot; "Crea ora" è disponibile dopo 24 h.
- **Prima di iniziare** (procedura di partenza, `docs/plans/M1.md` §8.2): "VPN sempre attiva" e "Blocca connessioni senza VPN" per HopWatch; Private DNS di Android su **"Automatico" o "Disattivato"** (con "Nome host" le query sono cifrate prima di HopWatch e il riferimento non conterrebbe i nomi chiesti); "Intercetta DNS" attivo con il DoT di HopWatch (ADR-051); **"Accesso all'utilizzo" concesso** (scelta dell'utente del 2026-11-29: il riferimento distingue il traffico in primo piano da quello in background), verificando che i flussi nuovi abbiano `appForeground`; spazio libero ≥ 2 GB; retention ≥ 30 giorni; build di release (mai quella di debug) e nessun aggiornamento di HopWatch durante la registrazione.
- **Snapshot**: un aggregato, senza flussi grezzi (formato sotto), salvato in `reference_snapshots.json` con `status = complete`. I flussi senza geo si completano con `LookupGeo` alla creazione.
- **Export** in JSON (`hopwatch-snapshot-v1`) solo via SAF (`CreateDocument`), su azione dell'utente, dopo un dialogo che dice cosa contiene e cosa no e che rivela abitudini. Nome proposto `hopwatch-snapshot-<nome>.json`. Nessun export automatico.
- **Import** via SAF (`OpenDocument`) nello stesso o in un altro profilo o dispositivo: al massimo 20 MB, `format` che inizia con `hopwatch-snapshot-v1`, salvato con `status = imported`.
- **Confronto** tra lo snapshot e un periodo corrente (aggregato al volo con lo stesso algoritmo) o un altro snapshot:
  - app nuove e app sparite;
  - per app: domini (eTLD+1), paesi e ASN aggiunti o rimossi; variazione dei volumi; aziende dalla M6;
  - "traffico di sistema" prima e dopo (es. SUPL dell'operatore dopo la SIM);
  - soglia minima configurabile per ignorare i domini visti una sola volta (rumore).

## Formato `hopwatch-snapshot-v1` (ADR-046)
```json
{
  "format": "hopwatch-snapshot-v1",
  "name": "Pixel pulito - dic 2026",
  "createdTs": 1765000000000,
  "period": {"from": 1764400000000, "to": 1765000000000},
  "coverage": {"vpnActiveMs": 595000000, "periodMs": 600000000, "sessions": 3},
  "os": {"name": "GrapheneOS", "release": "17", "sdk": 37, "build": "2026111801", "securityPatch": "2026-11-05"},
  "producer": {"app": "0.2.0", "engine": "engine/0.2.0+api.2", "geo": {"country": "2026-11", "asn": "2026-11"}},
  "userId": 0,
  "apps": [
    {"package": "app.vanadium.browser", "label": "Vanadium", "system": true,
     "versions": [{"code": 1, "name": "..."}],
     "flows": 812, "up": 1200000, "down": 54000000, "flowsNoDomain": 3, "flowsFailed": 40,
     "domains": {"grapheneos.org": {"flows": 20, "up": 1200, "down": 54000, "hosts": ["releases.grapheneos.org"]}},
     "asns": {"64500": {"org": "Example Org", "flows": 20, "up": 1200, "down": 54000}},
     "countries": {"CA": {"flows": 20, "up": 1200, "down": 54000}},
     "hourly": {"screenOn": {"up": [0, "...24 valori"], "down": ["..."]}, "screenOff": {"up": ["..."], "down": ["..."]}}}
  ],
  "system": [ {"name": "android.uid.system:1000", "...": "stessa struttura di apps, chiave name invece di package"} ]
}
```

Campi:
- `format`: stringa di versione; `name`: scelto dall'utente; `createdTs`, `period.from`/`period.to`: ms epoch UTC.
- `coverage`: tempo con la VPN attiva nel periodo (somma delle `sessions`), durata del periodo, numero di sessioni.
- `os`: nome, release, SDK, build e patch di sicurezza; `producer`: versione dell'app, del motore e mese di rilascio dei DB GeoIP; `userId`: profilo.
- `apps[]`: una voce per app (UID ≥ 10000 con package): package, label, app di sistema sì/no, versioni viste nel periodo; `flows` (numero), `up`/`down` (**byte**), `flowsNoDomain`, `flowsFailed` (dial falliti: in un riferimento pulito anche i tentativi sono informazione).
- `domains`: chiave = **eTLD+1** calcolato con la Public Suffix List (MPL-2.0, versionata nel repository a un commit fissato, risorsa di `:core:model`); per ognuno flussi, byte e `hosts`, l'elenco dei nomi completi visti. Gli IP letterali non diventano domini (contano in `flowsNoDomain`).
- `asns`: chiave = numero di ASN, con organizzazione, flussi e byte. `countries`: chiave = ISO 3166-1 alpha-2, con flussi e byte.
- `hourly`: byte su e giù per **ora locale** di inizio del flusso (24 valori), divisi per schermo acceso e spento all'apertura (approssimazione dichiarata: un flusso lungo conta tutto nell'ora in cui è iniziato).
- `system[]`: stessa struttura per gli UID < 10000 (nome da `getNameForUid`) e per i flussi con UID sconosciuto (`name: "unknown"`).
- Contatori sempre in byte e numeri di flussi, non frazioni: il confronto deve vedere anche le variazioni di volume.
- Aziende assenti in v1 (arrivano in M6 come campo in aggiunta).

**Esclusi**: qualunque IP (del dispositivo e di destinazione), porte, singoli flussi e i loro orari, query DNS singole, Android ID, numero di serie, modello, SSID e dati della rete, account.

**Compatibilità**: v1 resta sempre leggibile; i campi sconosciuti si ignorano (così si possono aggiungere campi senza cambiare versione); una versione maggiore più nuova (`hopwatch-snapshot-v2`) viene rifiutata con un messaggio. Il formato v1 si **congela** al merge del passo che lo implementa (P10a di M1).

## Privacy
- Nessun IP del dispositivo o di destinazione, nessun payload, nessun flusso singolo: solo aggregati.
- Lo snapshot può comunque rivelare abitudini (orari, servizi usati): avviso prima dell'export. Non va mai nel repository (è un dato personale).
- Con "Accesso all'utilizzo" HopWatch legge quale app è in primo piano, ma salva solo `appForeground` per flusso, non una cronologia d'uso (ADR-045).

## Criteri di accettazione
- [ ] Export → import → confronto con se stesso = nessuna differenza.
- [ ] Il confronto tra due snapshot sintetici produce le aggiunte e rimozioni attese, in ordine stabile.
- [ ] Il formato è versionato e retrocompatibile in lettura; campi sconosciuti ignorati, versioni maggiori rifiutate; import oltre 20 MB rifiutato.
- [ ] Nessun IP nel JSON prodotto (test che cerca pattern IPv4/IPv6).
- [ ] Durante una registrazione attiva la retention non cancella dati del periodo.
