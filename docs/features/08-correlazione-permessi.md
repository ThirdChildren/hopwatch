# 08 — Correlazione permessi ↔ traffico (Shizuku)

**Milestone**: M7 · **Agenti**: android-app (Shizuku), traffic-intel (correlazione)

## Obiettivo
"Alle 14:02 l'app X ha letto la posizione e 3 secondi dopo ha inviato 4 KB a `ads.example.com`." Collegare l'**accesso a dati sensibili** (posizione, microfono, fotocamera) al **traffico** che segue.

## Perché serve Shizuku
La cronologia degli AppOps di altre app non è leggibile da un'app normale. Shizuku (avviato via debug wireless, disponibile su GrapheneOS senza root) permette di eseguire chiamate con i privilegi della shell, che può leggere le statistiche degli AppOps.

## Design (da validare su GrapheneOS)
- Opzione A, più semplice: polling ogni 30–60 s dell'output di `appops get <pkg>` / `dumpsys appops` via Shizuku, parsing degli ultimi accessi (`time=`, `duration=`) per `FINE_LOCATION`, `COARSE_LOCATION`, `MONITOR_LOCATION`, `CAMERA`, `RECORD_AUDIO`.
- Opzione B, migliore: binder `IAppOpsService` via Shizuku con i watcher (`startWatchingActive` / `startWatchingNoted`) se i permessi della shell lo consentono. Verificare la disponibilità e scrivere una ADR.
- Eventi in `permission_events`.
- Correlazione: per ogni evento, i flussi della stessa app (UID) aperti o con upload in `[t, t + 30 s]`. Si calcolano il ritardo, i byte, i domini e il flag tracker.
- Presentazione: timeline per app con due tracce (permessi sopra, traffico sotto) e un evidenziatore delle coincidenze.

## Linguaggio
Mai "l'app ha inviato la tua posizione": il contenuto è cifrato. Usare "subito dopo aver letto la posizione, l'app ha inviato X KB a Y".

## Degradazione
Senza Shizuku la funzione è nascosta e c'è un link alla guida "Come attivarla". Shizuku va riavviato dopo ogni reboot: mostrare lo stato.

## Criteri di accettazione
- [ ] Un'app di test che legge la posizione e fa una richiesta HTTP genera una correlazione con il ritardo corretto (±1 intervallo di polling con l'opzione A).
- [ ] Senza Shizuku nessun errore, solo la funzione nascosta.
