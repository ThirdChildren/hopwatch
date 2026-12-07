# Integrazione con GrapheneOS

Target: **Pixel con GrapheneOS**, senza Google Play in sandbox (per ora), senza SIM (per ora). In futuro: telefono principale, SIM, profilo separato con WhatsApp e Telegram.

## Comportamenti di GrapheneOS da conoscere

- **Permesso Rete per app**: GrapheneOS permette di revocare l'accesso alla rete alle singole app (concesso di default per compatibilità). È più forte di un firewall basato su VPN: blocca anche l'accesso indiretto tramite API di sistema. → HopWatch **suggerisce** quando revocarlo, non cerca di sostituirlo.
- **Permesso Sensori**: lo stesso meccanismo per accelerometro, giroscopio, ecc. Non è osservabile dal traffico, ma può essere citato nei consigli.
- **Connessioni di default dell'OS**: documentate su https://grapheneos.org/faq#default-connections (aggiornamenti, app store, ora di rete, proxy SUPL/PSDS, connectivity check). Tutte passano dalla VPN **tranne i connectivity check**. → HopWatch le etichetta come "Sistema GrapheneOS" con una lista curata in `assets/grapheneos_domains.json` (con la fonte e la data di verifica; ricontrollarla quando cambia l'OS).
- **Connectivity check configurabili**: server GrapheneOS (default), server Google standard o disattivati, in Impostazioni → Rete e Internet.
- **Vanadium** (browser di sistema) fa connessioni proprie documentate nella stessa pagina.
- **Profili utente**: VPN separata per ogni profilo. Le impostazioni "VPN sempre attiva" e "Blocca connessioni senza VPN" sono per profilo.
- **Google Play in sandbox** (se installato in un profilo): app normali con UID propri (`com.google.android.gms`, `com.android.vending`, `com.google.android.gsf`). HopWatch le raggruppa sotto "Google Play (sandbox)".
- **Debug wireless** disponibile → Shizuku utilizzabile senza root (va riavviato dopo ogni reboot).
- **Niente root**: l'app non deve mai richiederlo né suggerirlo (romperebbe il verified boot).

## Da M0 (P6)
- **Permesso Rete revocato a HopWatch**: se è negato la VPN non parte (i socket del motore fallirebbero e il profilo resterebbe senza rete) e la Home offre il link a `ACTION_APPLICATION_DETAILS_SETTINGS`. **Verificato sul Pixel 9a (P7)**: `checkSelfPermission(INTERNET)` resta `GRANTED` anche a permesso revocato, mentre `socket(AF_INET)` fallisce con `EPERM`; per questo la Home e il servizio usano anche un socket di prova, creato e chiuso senza connetterlo (`NetworkAccess`, ADR-037). Revocato con la VPN attiva, GrapheneOS termina il processo di HopWatch e la VPN si chiude: la rete torna diretta.
- **"VPN sempre attiva" / "Blocca connessioni senza VPN"**: `isAlwaysOn()` e `isLockdownEnabled()` del servizio in esecuzione, riletti quando la Home torna in primo piano e prima di ogni "Ferma" (attivarli con la VPN già attiva non riavvia il servizio, ADR-038). Con always-on il pulsante Ferma è disattivato (con la spiegazione), la notifica non ha l'azione Ferma e uno stop chiesto dall'app viene ignorato: il sistema **non** riavvierebbe la VPN (mostra "Disconnected from always-on VPN"). Con il blocco la Home avverte che fermando HopWatch il telefono resta senza rete. L'avvio dal sistema arriva con l'azione `android.net.VpnService` e passa dallo stesso percorso (`startForeground` con `systemExempted`); sul Pixel parte 1,9 s dopo il primo sblocco (P7). Dopo un force-stop il sistema non la riavvia, nemmeno con always-on: con il blocco il telefono resta senza rete finché l'utente non apre HopWatch.
- **Rete locale (Android 17)**: serve `ACCESS_LOCAL_NETWORK` ("Dispositivi nelle vicinanze"), altrimenti con la VPN attiva nessuna app raggiunge la LAN (vedi scheda 01).

## Da M1 (P8b)
- **`QUERY_ALL_PACKAGES`**: serve a tradurre l'UID di un flusso in package, etichetta, `FLAG_SYSTEM` e versione (visibilità dei package, Android 11+); vale solo per il profilo corrente. App in sideload: le regole di Play su questo permesso non si applicano.
- **Accesso all'utilizzo** (`PACKAGE_USAGE_STATS`): Impostazioni → App → Accesso speciale → Accesso all'utilizzo (lo apre anche il pulsante nelle Impostazioni di HopWatch). Serve solo per `appForeground` (ADR-045, ADR-077); senza, il campo resta vuoto. La concessione dalla UI di GrapheneOS va verificata sul Pixel in P12.

## Funzionalità specifiche (F13)

1. **Checklist di configurazione** (Impostazioni → "Configura GrapheneOS"):
   - VPN sempre attiva per HopWatch nel profilo corrente? (rilevamento: `VpnService.isAlwaysOn()` API 29+)
   - Blocco delle connessioni senza VPN? (`VpnService.isLockdownEnabled()` API 29+)
   - Private DNS (P7b, P7c): la Home mostra la modalità letta da `LinkProperties` della VPN e della rete sottostante. Con "Intercetta DNS" acceso e "Automatico"/"Disattivato" le app chiedono i nomi a HopWatch, che li inoltra **cifrati (DNS over TLS) al resolver scelto in HopWatch** (Quad9 di default, ADR-051): per il DNS la rete e l'operatore vedono solo una connessione TLS verso il resolver (nome nell'SNI e impronta TLS), mentre restano visibili gli IP e, senza ECH, l'SNI delle connessioni delle app; il resolver vede i nomi e l'IP pubblico. Solo con "DNS della rete", o con il fallback acceso quando il resolver non risponde o il suo certificato non è valido, i nomi escono in chiaro verso i DNS della rete. Le app con un DNS proprio (DoH/DoT, IP letterali) non passano da HopWatch. "Nome host" → Android cifra le query prima di HopWatch, che vede solo il resolver: per la registrazione di riferimento va messo su "Automatico" o "Disattivato". Nome host solo sulla rete sottostante (`StrictNotApplied`, da verificare sul Pixel, finding 64): il resolver usato è quello scelto in HopWatch, non il nome impostato in Android; la Home lo dice e una notifica lo segnala alla prima comparsa nella sessione. Modalità non ancora letta → testo prudente; dopo 3 s senza notizie ripiega su "Automatico/Disattivato", salvo che la rete sottostante sia in "nome host" (allora resta prudente). Portali captive e nomi della LAN (`router.lan`) non si risolvono in DoT: passare a "DNS della rete" e tornare al DNS cifrato dalle Impostazioni quando si ha finito.
   - Accesso all'utilizzo (UsageStats) concesso?
   - Shizuku disponibile? (opzionale)
2. **Suggerimenti sul permesso Rete**:
   - app che non hanno mai fatto traffico utile ma contattano solo tracker → "Considera di revocare Rete";
   - app installata da poco che si connette subito in background;
   - azione: deep link a `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` per il package.
3. **Riconoscimento del traffico di sistema GrapheneOS** con una spiegazione ("aggiornamento OS", "ora di rete", "proxy SUPL per GPS").
4. **Avviso profili**: banner "Stai monitorando solo il profilo *X*. Per WhatsApp nel profilo *Y* installa e avvia HopWatch anche lì."
5. **Prima e dopo la SIM**: lo snapshot di riferimento (scheda 11) suggerisce di catturarne uno *prima* di inserire la SIM e di installare la messaggistica, per confrontarli dopo.

## Con la SIM (futuro)
- Il traffico dati mobile passa dalla VPN come il Wi-Fi → visibile.
- Chiamate, SMS e VoLTE dell'operatore **non** sono visibili (vedi `THREAT_MODEL.md`).
- Il SUPL dell'operatore può essere configurato dalla SIM: GrapheneOS offre opzioni per gestirlo. Mostrarlo se rilevato.
- L'app deve gestire bene i passaggi Wi-Fi ↔ mobile (`OnNetworkChanged`).
