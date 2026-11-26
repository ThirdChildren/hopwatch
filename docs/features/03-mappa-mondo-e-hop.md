# 03 — Mappa del mondo con connessioni e hop

**Milestone**: M2 (destinazioni, archi, timeline), M3 (hop, IXP, vista Rotta) · **Agenti**: geo-map (UI e dati), go-engine (traceroute), android-app (navigazione)

## Obiettivo
Rispondere a colpo d'occhio a "**dove vanno i miei dati, passando da dove?**", come gli header `Received:` di una email ma per ogni connessione, con l'onestà sull'incertezza.

## Esperienza utente

### Vista Mondo (default)
- Basemap offline (confini Natural Earth), tema chiaro e scuro.
- **Casa**: punto approssimativo (città).
- **Destinazioni**: cerchi clusterizzati; raggio ∝ log(byte); colore per la dimensione scelta:
  - *App* (colore per app, legenda con le prime 8);
  - *Azienda* (Meta, Google, Amazon, Cloudflare, Akamai, Microsoft, altro);
  - *Tracker* (rosso = tracker, grigio = altro);
  - *Giurisdizione* (IT, UE/SEE, adeguatezza UE, altro).
- Bordo **rosso** = posizione implausibile (scheda 02). Bordo **tratteggiato** = precisione solo a livello di paese.
- **Archi geodetici** casa → destinazione; spessore ∝ volume; opacità ∝ recenza.
- **Filtri** (chip in alto): periodo (live, 1 h, 24 h, 7 giorni, personalizzato), app, profilo, "solo schermo spento", azienda, paese, solo tracker, solo avvisi, solo implausibili.
- **Timeline**: barra in basso con un istogramma del traffico nel periodo; Play/Pausa e velocità 1×/10×/60×; gli archi si accendono quando la connessione si apre e sfumano alla chiusura. Utile per vedere "cosa è successo stanotte alle 3".
- **Live**: in modalità live le nuove connessioni appaiono con un'animazione breve; aggiornamento ≤ 1 Hz.

### Scheda destinazione (bottom sheet)
- IP, domini osservati, ASN e organizzazione, azienda, città o paese con la precisione, plausibilità con la spiegazione.
- App che l'hanno contattata (con i byte), primo e ultimo contatto, numero di flussi.
- Pulsanti: **"Traccia percorso"**, "Mostra connessioni", "Copia IP".

### Vista Percorso (hop)
Dopo "Traccia percorso":
- **Polilinea** casa → hop₁ → hop₂ → … → destinazione, solo per gli hop geolocalizzati. I segmenti verso hop non geolocalizzati sono tratteggiati e saltati.
- **Marcatori numerati** con il TTL. Colore per ASN (cambio di colore = cambio di rete o operatore). Badge **IXP** (es. "MIX Milano", "NaMeX Roma") quando l'IP dell'hop appartiene a un prefisso IXP.
- **Pannello Rotta** (lista sincronizzata con la mappa): `TTL · IP · rDNS · ASN/org · città (precisione) · RTT min/med`. Le righe `* * *` per gli hop che non rispondono.
- Note automatiche, per esempio: "Il traffico esce dalla rete del tuo operatore all'hop 4", "Attraversa l'IXP MIX di Milano", "Gli hop 7–9 non sono geolocalizzabili (indirizzi privati o non pubblicati)", "Ultimo hop prima del server: rete Meta".
- Con l'upstream WireGuard: il percorso mostra **casa → server VPN** (tracciato fuori dal tunnel solo se consentito) e poi un tratto "dentro il tunnel" stilizzato verso la destinazione, con la spiegazione.

## Design tecnico

### Traceroute (motore, `internal/probe`)
- Metodo primario: **UDP** verso porte alte (33434+) con `IP_TTL` / `IPV6_UNICAST_HOPS` crescente, `IP_RECVERR` / `IPV6_RECVERR`, e lettura con `recvmsg(MSG_ERRQUEUE)` → `sock_extended_err` + offender address (ICMP Time Exceeded / Port Unreachable). Non richiede root.
- Alternativa da valutare: socket ICMP "ping" (`SOCK_DGRAM` + `IPPROTO_ICMP`) se consentiti da `ping_group_range`.
- 3 sonde per TTL, max 30 hop, timeout 1 s per sonda, stop alla destinazione o dopo 5 TTL consecutivi senza risposta.
- Tutti i socket di sonda sono **protetti** (fuori dalla VPN), quindi:
  - vanno **vietati** di default quando l'upstream WireGuard è attivo (rivelerebbero la destinazione all'ISP);
  - rate limit: max 2 trace contemporanei, max 20 all'ora in modalità auto.
- Modalità: `off` / `manual` (default: solo con il pulsante) / `auto` (traccia automaticamente le destinazioni nuove con più di X KB, con limiti).
- **Validazione obbligatoria su GrapheneOS** (SELinux, comportamento di `IP_RECVERR` per le app non privilegiate). Se il metodo UDP non funziona, documentare il fallback in una nuova ADR.

### Geolocalizzazione degli hop
- MMDB (city se presente, altrimenti country), ASN, lookup IXP.
- **rDNS** degli hop (query PTR tramite il resolver upstream, solo per gli hop di un trace avviato dall'utente) con parser di hint: codici IATA e città comuni (`mil`, `mxp`, `lin`, `fco`, `rom`, `trn`, `fra`, `ams`, `lon`/`lhr`, `par`/`cdg`, `mad`, `nyc`, `iad`, `sjc`, …). L'hint rDNS conta più del GeoIP solo se il GeoIP è a livello di paese e l'hint è coerente con il paese.
- Gli indirizzi privati o CGNAT (RFC1918, 100.64/10) non vengono geolocalizzati: l'etichetta è "rete privata dell'operatore".

### Rendering (MapLibre Native, `feature/map`)
- `MapView` in Compose via `AndroidView`, lifecycle collegato.
- Sorgenti GeoJSON: `home`, `destinations` (cluster: true, clusterRadius 40), `arcs`, `trace_line`, `trace_hops`, `plausibility_circle`.
- Livelli: `fill` per i paesi, `line` per gli archi con `line-width` da data-driven expression, `circle` per le destinazioni e i cluster, `symbol` per il conteggio dei cluster e i numeri degli hop.
- Archi: interpolazione great-circle in Kotlin (64 punti), split all'antimeridiano; calcolo in background e cache per coppia (casa, destinazione).
- Aggiornamenti: `GeoJsonSource.setGeoJson` su diff, max 1 Hz; mai ricreare lo style.
- Limite di 2.000 destinazioni renderizzate; oltre, aggregazione per città o paese.
- Timeline: query Room per finestra temporale, interpolazione dell'opacità lato expression (`feature-state` o proprietà `age`).

### Dati
- `ip_info` (cache geo + plausibilità + azienda + giurisdizione).
- `traces`, `trace_hops`.
- Aggregazione per destinazione: query su `flows` raggruppata per `dstIp` (o per città se zoom < 3).

## Privacy
- Basemap offline; tile online solo opt-in, con l'avviso.
- Traceroute manuale di default; con l'upstream attivo è bloccato salvo opt-in con avviso esplicito ("le sonde partono fuori dal tunnel e rivelano la destinazione al tuo operatore").
- rDNS solo per i trace avviati dall'utente.

## Limiti da mostrare
- La geolocalizzazione degli IP dei router è spesso imprecisa; gli hop dentro MPLS o tunnel possono non comparire.
- Il percorso di ritorno può essere diverso da quello di andata.
- I server CDN e anycast sono "vicino a te" per costruzione: non dove finiscono i dati.

## Criteri di accettazione
- [ ] La vista Mondo mostra 24 ore di dati reali con meno di 1 s di caricamento su Pixel (dopo il primo avvio).
- [ ] Filtri e timeline funzionano insieme.
- [ ] Il traceroute verso 3 destinazioni (IT, DE, US) coincide per numero di hop e ASN (±1 hop) con `tracepath` da PC sulla stessa rete.
- [ ] Gli IXP italiani vengono riconosciuti negli hop quando attraversati.
- [ ] Con WireGuard attivo il pulsante "Traccia percorso" è disabilitato con la spiegazione (policy di default).
- [ ] Le attribuzioni sono visibili sulla mappa.
- [ ] Screenshot test per tema chiaro e scuro.
