# Roadmap

Ogni milestone termina con: test verdi, verifica su Pixel/GrapheneOS, `privacy-reviewer` OK e un APK installabile.

## M0 — Fondamenta
- Monorepo `engine/` + `android/`, Makefile, `gomobile bind` funzionante, aar collegato a `core/engine`.
- `HopVpnService` minimale: avvio/stop, motore che inoltra TCP/UDP (nessuna analisi). **Il telefono naviga normalmente con la VPN attiva.**
- CI: `go test`, `gradlew test lint`.
- Script `make geodata` (DB-IP country + ASN, Natural Earth).
- **Uscita**: navigazione, WhatsApp e Telegram funzionanti attraverso la VPN; throughput misurato.

## M1 — Cattura e riferimento pulito (F01, F11)
- Tracker dei flussi, UID, DNS intercept, SNI, eventi a batch → Room.
- DNS inoltrato in DoT verso un resolver configurabile (default Quad9), senza fallback in chiaro di default (ADR-051).
- Dataset GeoIP nell'APK di release, con mirror nelle Release del repository (ADR-048).
- Lista connessioni live e storico, dettaglio, filtri base.
- GeoIP country + ASN nei flussi.
- **Snapshot di riferimento**: creazione, export JSON, import, confronto base.
- Stato schermo e app in primo piano.
- **Uscita**: registrazione di 7 giorni del telefono "pulito", con export.

## M2 — Mappa e plausibilità (F02, F03 base)
- RTT passivo, punto di casa (manuale o dall'IP pubblico), calcolo della plausibilità.
- Mappa MapLibre offline: destinazioni, archi, cluster, filtri, bottom sheet di dettaglio, timeline.
- DB city opzionale (download su richiesta).
- QUIC SNI.

## M3 — Hop e percorsi (F03 hop)
- Traceroute UDP + `IP_RECVERR` (validazione su GrapheneOS), fallback documentato se non funziona.
- Geolocalizzazione degli hop, ASN, IXP (PeeringDB), hint rDNS.
- Percorso hop-per-hop sulla mappa e vista "Rotta".
- Policy delle sonde (manuale/auto, rate limit).

## M4 — Chiamate e avvisi (F04)
- STUN e flussi media, tabella `voip_apps`, rilevatore di IP esposto.
- Sistema di avvisi (DB, notifiche, schermata Avvisi, azioni).

## M5 — Upstream WireGuard (F10)
- Import della config (file o QR), Keystore, dialer WireGuard, cambio a caldo, policy delle sonde con upstream.

## M6 — Intelligence (F05, F06, F07, F13)
- Comportamento normale per app e anomalie, diff dopo gli aggiornamenti, aziende/tracker/giurisdizioni, riepilogo giornaliero e settimanale.
- Integrazione GrapheneOS: suggerimenti sul permesso Rete, controlli su VPN sempre attiva e blocco delle connessioni senza VPN.

## M7 — Correlazione permessi (F08)
- Shizuku, polling e/o watcher degli AppOps, timeline combinata permessi + traffico.

## M8 — Sperimentale (F09, F01-PCAP)
- "Cosa vede l'operatore" con modalità di etichettatura.
- Export PCAP/PCAPNG.

## M9 — Opzionale (F12)
- MITM per le app che lo consentono, disattivato di default.

## Backlog / idee
- Blocco semplice per app o dominio (firewall leggero).
- Widget e tile Quick Settings con i contatori.
- Report PDF settimanale locale.
- Supporto a più upstream (Tor via SOCKS, se richiesto).
