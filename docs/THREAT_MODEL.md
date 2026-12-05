# Limiti e modello di minaccia

## Cosa protegge HopWatch
HopWatch è uno strumento di **visibilità**: ti fa vedere cosa fanno le app sul tuo telefono, così puoi decidere (revocare permessi, cambiare impostazioni, disinstallare). Non è un antivirus né un anonimizzatore.

### Minacce che aiuta a scoprire
- App che contattano tracker, SDK pubblicitari o analytics, soprattutto in background.
- App che inviano dati subito dopo aver letto la posizione (con Shizuku).
- **Esposizione dell'IP**, e quindi della posizione approssimativa, nelle chiamate peer-to-peer.
- Cambi di comportamento dopo un aggiornamento.
- Server in giurisdizioni inattese.

### Minacce che NON copre
- Contenuto dei messaggi o delle chiamate (cifrati end-to-end).
- Malware con privilegi di sistema o exploit del kernel o del baseband.
- Sorveglianza dell'operatore mobile tramite la rete cellulare.

## Cosa l'app NON può vedere (da mostrare nella UI, sezione "Cosa non vedo")

| Cosa | Perché |
|---|---|
| Contenuto dei messaggi WhatsApp/Telegram/Signal | Cifratura end-to-end e trasporto cifrato con pinning |
| Chiamate e SMS dell'operatore (anche VoLTE/VoWiFi) | Viaggiano su reti IMS separate, fuori dalla VPN delle app |
| Posizione che l'operatore ricava dalle celle | Avviene nella rete radio, non nel traffico IP del telefono |
| Connectivity check di GrapheneOS | Non passano dalla VPN (servono a verificare ogni rete sottostante) |
| Query DNS in M0 (anche con Private DNS) | Senza DNS fittizio `netd` le risolve direttamente sulla rete sottostante, fuori dalla VPN (ADR-034); il DNS fittizio arriva in M1 |
| Ping (ICMP) in M0 | Non viene inoltrato: nessuna risposta finché la VPN è attiva (ADR-027) |
| Traffico di altri profili utente | Ogni profilo ha la sua VPN: serve un'istanza dell'app per profilo |
| Traffico prima che la VPN parta all'avvio | Va attivato "VPN sempre attiva" + "Blocca connessioni senza VPN" |
| Query DNS con Private DNS in modalità "nome host" | Sono cifrate (DoT): si vede solo il resolver |
| Nome del sito con ECH | Il ClientHello è cifrato: ripiego sulla cache DNS, se disponibile |
| Traffico delle app escluse dalla VPN | Per scelta dell'utente |

## Rischi introdotti dall'app stessa

| Rischio | Mitigazione |
|---|---|
| Il DB è una cronologia completa delle connessioni | Storage interno, `allowBackup=false`, retention, export esplicito, nessun ContentProvider esportato |
| L'app vede tutto il traffico: un bug può romperlo o farlo trapelare | Forwarding semplice e testato, crash → stop pulito + notifica, revisione `privacy-reviewer` |
| Permessi sulle altre app: `QUERY_ALL_PACKAGES` (package, etichetta e versione di tutte le app del profilo) e, se concesso, `PACKAGE_USAGE_STATS` (cronologia d'uso di tutte le app del profilo) | Package letti solo per gli UID visti nei flussi, nessuna enumerazione completa, salvati in `apps`/`app_versions` (storage interno, mai fuori dal telefono). Accesso all'utilizzo: accesso speciale concesso solo dall'utente, usato solo se attivato anche nelle Impostazioni di HopWatch (spento di default, ADR-045); al flush si leggono solo gli eventi RESUMED/PAUSED/STOPPED degli ultimi 30 minuti, la cronologia resta in memoria e su disco va solo `appForeground`. Un HopWatch compromesso con l'accesso concesso vedrebbe la cronologia d'uso di tutte le app del profilo |
| DoT di HopWatch (ADR-051, ADR-079) | Certificato verificato sulle CA di sistema, mai quelle aggiunte dall'utente (un proxy MITM installato dall'utente non legge le query); nessun fallback in chiaro di default. Limiti: nessun controllo della revoca (OCSP/CRL), come la maggior parte delle app Android; le CA di sistema disattivate dall'utente sono escluse solo se `/data/misc/user/<n>/cacerts-removed` è leggibile dall'app (da verificare sul Pixel). La rete vede lo SNI del resolver (es. `dns.quad9.net`), l'impronta TLS di Go e la dimensione delle query (padding a 128 byte solo per quelle con EDNS(0)); il resolver vede le query e l'IP pubblico del telefono, ma senza ripresa della sessione TLS non può collegare reti diverse con un ticket. Con il fallback `network` attivo, chi blocca la porta 853 o falsifica il certificato ottiene le query in chiaro: la UI di P7c lo dice. Le connessioni DoT del motore sono traffico proprio dell'app, non flussi: vanno elencate in "Informazioni" |
| Le sonde attive rivelano le destinazioni a terzi | Disattivate di default; vietate con l'upstream WireGuard salvo opt-in; rate limit |
| Le tile mappa online rivelano dove guardi | Basemap offline di default; online solo con opt-in |
| La CA del MITM, se compromessa, permette l'intercettazione | Funzione opzionale, chiave generata sul dispositivo e mai esportata, rimozione guidata, avviso |
| Le chiavi WireGuard | Cifrate con Android Keystore |
| Supply chain (dipendenze) | Lista minima, niente SDK proprietari, verifica delle licenze, dipendenze bloccate (lockfile, `go.sum`) |

## Note legali
- L'app è pensata per analizzare il **proprio** dispositivo. Intercettare il traffico di altri senza consenso può essere illegale.
- I dataset hanno licenze con obbligo di attribuzione (vedi `DATA_SOURCES.md`).
- Questo documento non è una consulenza legale.
