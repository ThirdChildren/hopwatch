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
| Query DNS con "Intercetta DNS" spento | Senza DNS fittizio `netd` le risolve direttamente sulla rete sottostante, fuori dalla VPN (ADR-034) |
| Ping (ICMP) in M0 | Non viene inoltrato: nessuna risposta finché la VPN è attiva (ADR-027) |
| Traffico di altri profili utente | Ogni profilo ha la sua VPN: serve un'istanza dell'app per profilo |
| Traffico prima che la VPN parta all'avvio | Va attivato "VPN sempre attiva" + "Blocca connessioni senza VPN" |
| Query DNS con Private DNS in modalità "nome host" | Sono cifrate (DoT): si vede solo il resolver |
| Query DNS di un'app con un proprio resolver via TCP o cifrato (DoH/DoT) | Si vede solo la connessione verso il resolver (finding 59) |
| Query ripetute servite dalla cache di Android o dell'app stessa | Non arrivano a HopWatch |
| Quale app ha chiesto un nome | Le query passano da `netd`: se il motore non ottiene l'UID dell'app, attribuzione per correlazione con il flusso successivo, che può sbagliare o non riuscire; le risposte DNS osservate sui flussi UDP/53 di un'app hanno l'UID del flusso (ADR-086) |
| Nome mostrato per un IP quando viene dal DNS (QUIC, ECH, connessioni senza nome in chiaro) | È l'ultimo nome chiesto per quell'IP tramite il DNS di HopWatch da una qualunque app: con server condivisi può essere un altro sito, e un'app può cambiarlo chiedendo un nome che punta a quell'IP. Le risposte del DNS proprio di un'app (in chiaro, UDP/53) non sostituiscono un nome ancora valido del DNS di HopWatch (finding 57, ADR-093); danno però il nome, valido anche per le altre app, agli IP che il DNS di HopWatch non ha risolto, il cui nome è scaduto o è uscito dalla cache (16 384 voci: un'app può riempirla apposta), e quel nome lo sceglie il server dell'app. Con "Intercetta DNS" spento vale solo questa seconda regola. È un indizio, non una prova |
| Nome del sito con ECH | Il ClientHello è cifrato: si usa il nome dal DNS, con i limiti della riga precedente |
| Nome del sito in QUIC | Fino a M2 solo dal DNS, con gli stessi limiti |
| Multicast e broadcast | Quello che entra nella VPN viene scartato senza registrarlo (alcune app potrebbero non trovare i dispositivi in rete locale); quello che il sistema manda direttamente sul Wi-Fi non passa da HopWatch |
| Posizione reale del server | Il paese è quello in cui DB-IP colloca l'IP: CDN, anycast e VPN lo falsano (finding 26) |
| Traffico delle app escluse dalla VPN | Per scelta dell'utente |

## Rischi introdotti dall'app stessa

| Rischio | Mitigazione |
|---|---|
| Resolver DoT di default scelto da HopWatch (Quad9, una terza parte): riceve i nomi chiesti e l'IP pubblico del telefono senza che l'utente l'abbia selezionato; con il filtro di Quad9 i domini bloccati sono indistinguibili da quelli inesistenti (NXDOMAIN con `origin: resolver`) | Scelta nelle Impostazioni (Quad9 senza filtro, Cloudflare, personalizzato, "DNS della rete" in chiaro), con il filtro detto accanto alla scelta e l'informativa del resolver linkata (aperta nel browser solo al tocco); connessioni elencate in "Informazioni → Connessioni di HopWatch" (P7c) |
| DNS privato "nome host" non applicato alla VPN (`StrictNotApplied`, da verificare sul Pixel, finding 64): il resolver usato non è quello scelto in Android | Le query vanno al resolver scelto in HopWatch (DoT di default, in chiaro solo con "DNS della rete"); avviso nella Home e notifica sul canale degli errori alla prima comparsa nella sessione, senza nome del resolver (P7c) |
| Resolver che risponde ma rifiuta le query (SERVFAIL, NOTIMP, REFUSED): il motore lo considera funzionante | Kotlin lo rileva dagli eventi `dns` (almeno 3 nomi distinti in almeno 10 s, senza NOERROR o NXDOMAIN in mezzo; ADR-097): card d'errore e notifica; nessuna query esce in chiaro (il fallback non vale per un rcode). Falsi positivi possibili con domini a DNSSEC rotto, da osservare in P12 |
| Resolver personalizzato salvato non più valido (impostazioni danneggiate, validazione più severa dopo un aggiornamento) | La sessione parte senza intercettazione: Android risolve come senza HopWatch (in chiaro verso i DNS della rete, salvo il DNS privato di Android); Home, Informazioni, Impostazioni e una notifica lo dicono (ADR-094) |
| Il DB è una cronologia completa delle connessioni | Storage interno, `allowBackup=false`, retention, export esplicito, nessun ContentProvider esportato |
| L'app vede tutto il traffico: un bug può romperlo o farlo trapelare | Forwarding semplice e testato, crash → stop pulito + notifica, revisione `privacy-reviewer` |
| Permessi sulle altre app: `QUERY_ALL_PACKAGES` (package, etichetta e versione di tutte le app del profilo) e, se concesso, `PACKAGE_USAGE_STATS` (cronologia d'uso di tutte le app del profilo) | Package letti solo per gli UID visti nei flussi, nessuna enumerazione completa, salvati in `apps`/`app_versions` (storage interno, mai fuori dal telefono). Accesso all'utilizzo: accesso speciale concesso solo dall'utente, usato solo se attivato anche nelle Impostazioni di HopWatch (spento di default, ADR-045); al flush si leggono solo gli eventi RESUMED/PAUSED/STOPPED degli ultimi 30 minuti, la cronologia resta in memoria e su disco va solo `appForeground`. Un HopWatch compromesso con l'accesso concesso vedrebbe la cronologia d'uso di tutte le app del profilo |
| DoT di HopWatch (ADR-051, ADR-079) | Certificato verificato sulle CA di sistema, mai quelle aggiunte dall'utente (un proxy MITM installato dall'utente non legge le query); nessun fallback in chiaro di default. Limiti: nessun controllo della revoca (OCSP/CRL), come la maggior parte delle app Android; le CA di sistema disattivate dall'utente sono escluse solo se `/data/misc/user/<n>/cacerts-removed` è leggibile dall'app (da verificare sul Pixel). La rete vede lo SNI del resolver (es. `dns.quad9.net`), l'impronta TLS di Go e la dimensione delle query (padding a 128 byte solo per quelle con EDNS(0)); il resolver vede le query e l'IP pubblico del telefono, ma senza ripresa della sessione TLS non può collegare reti diverse con un ticket. Con il fallback `network` attivo, chi blocca la porta 853 o falsifica il certificato ottiene le query in chiaro: le Impostazioni lo dicono accanto all'interruttore (spento di default). Le app con un DNS proprio (DoH/DoT, IP letterali) non passano dal DNS fittizio. Un resolver personalizzato deve avere un certificato di una CA pubblica; in LAN richiede `ACCESS_LOCAL_NETWORK` (Android 17) e funziona solo su quella LAN, altrove fallisce. Le connessioni DoT del motore sono traffico proprio dell'app, non flussi: elencate in "Informazioni → Connessioni di HopWatch" (P7c, finding 48) |
| Snapshot di riferimento esportato (P10a, scheda 11) | Export solo su azione dell'utente via SAF, dopo un dialogo che dice cosa contiene e cosa no. Il file resta un dato personale: rivela abitudini orarie (schermo acceso/spento), app installate con il nome nella lingua del telefono, versione di sistema (build solo su GrapheneOS, dove è pubblica), nomi completi degli host (possono contenere nomi di account o di dispositivi), ASN e nodi CDN (operatore e zona, es. `rrN---sn-xxxx.googlevideo.com`). Non contiene IP, porte, singole connessioni e i loro orari, singole query DNS, nomi della rete locale (destinazioni non pubbliche, TLD fuori dalla sezione ICANN o `arpa`) né host con un IPv4 nel nome (`ec2-1-2-3-4…`, `….nip.io`, `….plex.direct`: resta solo l'eTLD+1). Limite noto: un IPv6 scritto dentro un nome non si riconosce. Una cartella sincronizzata con il cloud fa uscire il file dal telefono; le copie esportate non le cancella HopWatch |
| Snapshot importato (input non fidato) | Al massimo 20 MiB letti con un limite; prima del parsing annidamento ≤ 32 e ≤ 2 000 000 token, `format` solo di primo livello; parsing diretto nel modello senza albero JSON; `OutOfMemoryError`/`StackOverflowError` diventano un rifiuto, mai un crash del processo (e della VPN); validazione di tipi e intervalli, chiavi duplicate e nomi non normalizzati rifiutati, caratteri Cc/Cf tolti dai testi mostrati; ricodifica fuori dal lock dell'ingestor. Al peggio un rifiuto o uno snapshot falso mostrato nel confronto (ADR-085) |
| Dati rimasti nel file del DB dopo una cancellazione | "Elimina tutti i dati" (solo con la VPN ferma) svuota tutte le tabelle e `sqlite_sequence` in una transazione, poi `wal_checkpoint(TRUNCATE)` e `VACUUM`: le righe non restano nelle pagine libere né nel WAL (se il checkpoint è bloccato da un lettore la UI lo dice). Non copre le copie esportate, eventuali backup esterni, il wear-leveling della flash (la protezione resta la cifratura file-based) e le impostazioni, che restano. La retention invece non compatta il file |
| Le sonde attive rivelano le destinazioni a terzi | Disattivate di default; vietate con l'upstream WireGuard salvo opt-in; rate limit |
| Le tile mappa online rivelano dove guardi | Basemap offline di default; online solo con opt-in |
| La CA del MITM, se compromessa, permette l'intercettazione | Funzione opzionale, chiave generata sul dispositivo e mai esportata, rimozione guidata, avviso |
| Le chiavi WireGuard | Cifrate con Android Keystore |
| Supply chain (dipendenze) | Lista minima, niente SDK proprietari, verifica delle licenze, dipendenze bloccate (lockfile, `go.sum`) |

## Note legali
- L'app è pensata per analizzare il **proprio** dispositivo. Intercettare il traffico di altri senza consenso può essere illegale.
- I dataset hanno licenze con obbligo di attribuzione (vedi `DATA_SOURCES.md`).
- Questo documento non è una consulenza legale.
