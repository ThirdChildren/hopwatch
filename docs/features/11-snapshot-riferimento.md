# 11 — Snapshot di riferimento ("telefono pulito")

**Milestone**: M1 · **Agenti**: android-app, traffic-intel

## Obiettivo
Registrare oggi il comportamento del telefono **senza SIM, senza social e senza Google**, per confrontarlo con quello di domani (SIM, WhatsApp, Telegram, profilo nuovo). Il confronto è possibile solo se il riferimento esiste *prima*.

## Comportamento
- Procedura guidata "Crea riferimento": durata consigliata 7 giorni (minimo 24 ore), con un contatore. Alla fine si crea lo snapshot.
- Lo snapshot è un aggregato (niente flussi grezzi):
  - per app: domini (eTLD+1), ASN, aziende, paesi, byte per fascia oraria, schermo acceso/spento;
  - sistema GrapheneOS separato;
  - metadati: versione OS, data, profilo, nome scelto dall'utente.
- **Export** in JSON (`hopwatch-snapshot-v1`) tramite SAF; **import** nello stesso o in un altro profilo.
- **Confronto** tra lo snapshot e un periodo corrente o un altro snapshot:
  - app nuove e app sparite;
  - per app: domini, aziende e paesi aggiunti o rimossi; variazione del volume;
  - "traffico di sistema" prima e dopo (es. SUPL dell'operatore dopo la SIM).

## Formato (schema sintetico)
```json
{
  "format": "hopwatch-snapshot-v1",
  "name": "Pixel pulito - nov 2026",
  "createdTs": 1764150000000,
  "period": {"from": 1763545200000, "to": 1764150000000},
  "os": {"name": "GrapheneOS", "build": "..."},
  "userId": 0,
  "apps": [
    {"package": "app.vanadium.browser", "label": "Vanadium",
     "domains": {"grapheneos.org": {"up": 1200, "down": 54000}},
     "asns": [...], "companies": [...], "countries": {"CA": 0.8, "FR": 0.2},
     "hourly": {"screenOn": [...24], "screenOff": [...24]}}
  ],
  "system": {...}
}
```

## Privacy
- Nessun IP del dispositivo, nessun payload, nessun flusso singolo: solo aggregati.
- Lo snapshot può comunque rivelare abitudini (orari, servizi usati): avviso prima dell'export.

## Criteri di accettazione
- [ ] Export → import → confronto con se stesso = nessuna differenza.
- [ ] Il confronto tra due snapshot sintetici produce le aggiunte e rimozioni attese.
- [ ] Il formato è versionato e retrocompatibile in lettura.
