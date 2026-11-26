# PRD — HopWatch

## 1. Problema
Uno smartphone apre di continuo connessioni in background che l'utente non vede: app di messaggistica, servizi di sistema, SDK pubblicitari e tracker. Chi tiene alla privacy, per esempio su GrapheneOS, vuole sapere:
- **quale app** parla, **con chi** (dominio, azienda) e **dove** (paese, percorso);
- **quando**, soprattutto con lo schermo spento;
- se qualcosa **rivela la sua posizione**, per esempio l'IP esposto nelle chiamate peer-to-peer;
- se un'app **cambia comportamento**, per esempio dopo un aggiornamento.

Gli strumenti esistenti (PCAPdroid, NetGuard, TrackerControl, RethinkDNS) catturano bene ma **interpretano poco**: mostrano liste di connessioni, non risposte.

## 2. Utente target
- Primario: un utente esperto di privacy con un **Pixel su GrapheneOS**, senza servizi Google. Oggi il telefono non ha SIM né app social; in futuro sarà il telefono principale, con WhatsApp e Telegram in un profilo separato e una SIM.
- Secondario: chiunque abbia Android 10+ e voglia capire il traffico del proprio telefono.

## 3. Obiettivi
1. Vedere il 100% del traffico IP del profilo in cui l'app gira (esclusi i limiti di sistema documentati) attribuito all'app.
2. Rappresentarlo su una **mappa del mondo con percorsi e hop**, onesta sull'incertezza.
3. Generare **pochi avvisi utili** su ciò che conta per la privacy: IP esposto, anomalie, novità dopo gli aggiornamenti, accesso alla posizione seguito da traffico.
4. Funzionare **senza root, senza Google, senza server esterni**, con un impatto sulla batteria accettabile.

## 4. Non-obiettivi
- Leggere i contenuti cifrati end-to-end (impossibile e non desiderato).
- Firewall avanzato come prodotto principale. Un blocco semplice per app o dominio può arrivare più avanti; per il controllo forte si rimanda al permesso Rete di GrapheneOS.
- Supporto iOS.
- Monitoraggio di dispositivi altrui. L'app è per il **proprio** telefono.

## 5. Requisiti funzionali (sintesi; dettagli nelle schede)

| ID | Requisito | Priorità | Scheda |
|---|---|---|---|
| F01 | Cattura locale via `VpnService`; attribuzione dell'UID; dominio da DNS/SNI/QUIC; byte, pacchetti, orari; stato schermo e app in primo piano; export PCAP opzionale | P0 | 01 |
| F02 | GeoIP (paese, città, ASN, organizzazione) offline; RTT passivo; verifica di plausibilità con la velocità della luce | P0 | 02 |
| F03 | **Mappa del mondo**: destinazioni, archi, cluster, filtri, timeline animata, **percorso hop-per-hop** con IXP e ASN, dettaglio della destinazione | P0 (base) / P1 (hop) | 03 |
| F04 | Rilevatore di IP esposto nelle chiamate WhatsApp/Telegram/Signal, con istruzioni per l'impostazione corretta | P1 | 04 |
| F05 | Comportamento normale per app e avvisi di anomalia (domini o paesi nuovi, upload a schermo spento, attività notturna) | P1 | 05 |
| F06 | Diff dei domini e degli ASN dopo l'aggiornamento di un'app | P1 | 06 |
| F07 | Classificazione aziende, tracker, giurisdizioni; riepilogo "chi ha saputo che eri online" | P1 | 07 |
| F08 | Correlazione accesso posizione/microfono/fotocamera ↔ traffico (Shizuku, opzionale) | P2 | 08 |
| F09 | "Cosa vede l'operatore": inferenza dell'attività dai metadati (sperimentale) | P3 | 09 |
| F10 | Upstream WireGuard: inoltro del traffico a un provider VPN dell'utente | P1 | 10 |
| F11 | Snapshot di riferimento ("telefono pulito"), export/import e confronto | P0 | 11 |
| F12 | MITM opzionale per le app che lo consentono, disattivato di default | P3 | 12 |
| F13 | Integrazione GrapheneOS: suggerimenti sul permesso Rete, controllo di VPN sempre attiva e blocco delle connessioni senza VPN, avvisi sui limiti per profilo | P1 | GRAPHENEOS.md |

## 6. Requisiti non funzionali
- **Privacy**: nessun dato verso l'esterno; tutto offline di default (vedi le regole d'oro in `CLAUDE.md`).
- **Prestazioni**: throughput ≥ 80% della linea su Wi-Fi 300 Mbit/s; latenza aggiunta mediana < 2 ms.
- **Batteria**: consumo aggiuntivo in standby ≤ 3%/giorno (obiettivo, da misurare).
- **Affidabilità**: se il motore va in crash, la VPN si chiude in modo pulito e l'utente riceve una notifica. Niente rete "morta" senza spiegazione.
- **Storage**: retention configurabile (default 30 giorni per i flussi grezzi, 1 anno per gli aggregati); DB tipico < 200 MB.
- **Accessibilità**: TalkBack, contrasto, dimensioni dei caratteri dinamiche.
- **Lingua**: italiano; predisposto per l'inglese.

## 7. Schermate principali
1. **Home**: stato della cattura, contatori del giorno, avvisi recenti, "app più attive a schermo spento".
2. **Connessioni**: lista live e storico con filtri (app, profilo, dominio, paese, tracker, background); dettaglio del flusso.
3. **Mappa**: vedi la scheda 03.
4. **App**: per app → domini, aziende, paesi, grafico orario, comportamento normale, cronologia versioni con diff, permessi correlati.
5. **Avvisi**: elenco con spiegazione, prove e azioni.
6. **Riepilogo**: giornaliero/settimanale, aziende, giurisdizioni, confronto con lo snapshot di riferimento.
7. **Impostazioni**: DNS upstream, WireGuard, sonde, dataset, retention, export, Shizuku, MITM, "Cosa l'app non vede".

## 8. Metriche di successo (personali)
- Ogni connessione in background di WhatsApp/Telegram ha un'app, un dominio o un'azienda e un paese attribuiti.
- Zero falsi positivi dell'avviso IP esposto nelle chiamate di gruppo e con la protezione IP attiva.
- Il riepilogo settimanale si legge in meno di 1 minuto e porta ad almeno un'azione (revoca di un permesso, cambio di un'impostazione) nel primo mese.
