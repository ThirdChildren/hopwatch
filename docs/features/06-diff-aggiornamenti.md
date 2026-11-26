# 06 — Diff dopo gli aggiornamenti delle app

**Milestone**: M6 · **Agenti**: traffic-intel, android-app

## Obiettivo
"WhatsApp 2.26.x ha iniziato a contattare 3 nuovi domini": vedere cosa cambia in rete quando un'app si aggiorna.

## Design
- `BroadcastReceiver` per `ACTION_PACKAGE_REPLACED` / `ACTION_PACKAGE_ADDED` → riga in `app_versions`. Fallback: confronto del `versionCode` all'avvio e periodico.
- Ogni flusso registra `appVersionCode`.
- `version_snapshots`: alla chiusura della finestra di una versione (o dopo 7 giorni dall'arrivo della nuova) si salvano gli insiemi di domini, ASN e paesi.
- Diff tra la versione N-1 (ultimi 14 giorni prima dell'aggiornamento) e la N (primi 7 giorni dopo): aggiunte, rimozioni, variazione del volume per dominio.
- Avviso `info` con l'elenco; `warn` se tra le aggiunte ci sono tracker o paesi nuovi fuori UE.

## UI
Schermata App → tab "Versioni": timeline delle versioni con i badge "+3 domini / −1".

## Criteri di accettazione
- [ ] Con un aggiornamento simulato (fixture) il diff è corretto.
- [ ] Nessun diff rumoroso per le CDN che ruotano gli IP: il confronto usa eTLD+1 e ASN, non gli IP.
