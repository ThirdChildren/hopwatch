# Fonti dati e licenze

Tutti i dataset sono **locali**. Il download avviene solo con `make geodata` (sviluppo) o su azione esplicita dell'utente nell'app (aggiornamento). Ogni attribuzione compare nella schermata "Informazioni" e, dove serve, sulla mappa.

| Dataset | Uso | Licenza | Attribuzione | Aggiornamento | Nell'APK? |
|---|---|---|---|---|---|
| DB-IP **IP to Country Lite** (MMDB) | paese dell'IP | CC BY 4.0 | "IP Geolocation by DB-IP" con link a db-ip.com | mensile | sì |
| DB-IP **IP to ASN Lite** (MMDB) | ASN + organizzazione | CC BY 4.0 | come sopra | mensile | sì |
| DB-IP **IP to City Lite** (MMDB) | città + coordinate | CC BY 4.0 | come sopra | mensile | **no**: download opzionale (circa 19 MB compresso, molto più grande decompresso) |
| **PeeringDB** (`ix`, `ixpfx`) | riconoscimento IXP negli hop | verificare l'Acceptable Use Policy di PeeringDB | "Data from PeeringDB" | trimestrale | sì (trie compatto) |
| **Natural Earth** Admin 0 Countries 1:50m | basemap offline | pubblico dominio | facoltativa (cortesia) | raro | sì (GeoJSON semplificato) |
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
- Da M0 (ADR-018): `data/geodata.lock` fissa URL e SHA-256 di ogni file. DB-IP pubblica MD5/SHA1 sulla pagina di download (https://db-ip.com/db/download/ip-to-country-lite), da confrontare a ogni aggiornamento del lock (`make geodata-update`). Natural Earth non pubblica checksum: si usa un tag immutabile di `nvkelso/natural-earth-vector` (v5.1.2) con SHA-256 fissato al primo download.
- Se gli asset `geo/` sono presenti, l'APK li contiene: l'attribuzione DB-IP deve comparire nella schermata "Informazioni" già da M0.
