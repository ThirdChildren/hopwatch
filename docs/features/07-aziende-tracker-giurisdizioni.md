# 07 — Aziende, tracker e giurisdizioni

**Milestone**: M6 · **Agenti**: traffic-intel, geo-map

## Obiettivo
Tradurre IP e domini in **chi** (azienda madre) e **sotto quale legge** (giurisdizione), con un riepilogo comprensibile.

## Classificazione
- **Azienda**: ASN → gruppo (tabella curata `companies.json`: es. AS32934 → Meta; gli ASN di Google, Amazon, Microsoft, Cloudflare, Akamai, Fastly, Apple…) e, in alternativa, eTLD+1 → gruppo (es. `whatsapp.net` → Meta). Nota: una CDN (Cloudflare, Akamai) è l'*intermediario*, non il destinatario finale; mostrarlo come "via Cloudflare".
- **Tracker**: dominio → categoria (advertising, analytics, social, fingerprinting) da liste con licenza compatibile (vedi `DATA_SOURCES.md`).
- **Giurisdizione** del server (dal paese): `IT`, `UE/SEE`, `Adeguatezza UE` (paesi con decisione di adeguatezza della Commissione), `Altro`. Separatamente, il paese della sede dell'azienda (dalla tabella), perché una società USA con server a Francoforte resta soggetta anche alla legge USA.

## Riepilogo giornaliero e settimanale
- "Oggi **14 aziende** hanno saputo che eri online. Le prime 5: Meta (WhatsApp, 3.2 MB), Google (Vanadium, …), …"
- "Il **12%** del traffico è andato a server fuori dall'UE."
- "**3 app** hanno contattato tracker a schermo spento."
- Confronto con la settimana precedente e con lo snapshot di riferimento (scheda 11).

## Criteri di accettazione
- [ ] Ogni flusso con un ASN noto ha un'azienda o "Altro".
- [ ] Il riepilogo si legge in meno di 1 minuto (max 6 righe più un grafico).
- [ ] I testi distinguono il "server in" dalla "azienda con sede in".
