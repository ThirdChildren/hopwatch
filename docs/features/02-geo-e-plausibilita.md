# 02 — GeoIP e plausibilità con la velocità della luce

**Milestone**: M1 (country/ASN), M2 (city, RTT, plausibilità) · **Agenti**: geo-map, go-engine

## Obiettivo
Dire **dove** si trova un server e **quanto è affidabile** questa informazione, smascherando le geolocalizzazioni sbagliate e gli anycast.

## Dati
DB-IP Lite country + ASN (nell'APK), city opzionale. Vedi `DATA_SOURCES.md`. Lookup nel motore, con cache.

Da M0 i file arrivano con `make geodata` (lock SHA-256 in `data/geodata.lock`) in `android/app/src/main/assets/geo/`: `dbip-country-lite.mmdb`, `dbip-asn-lite.mmdb` e `ne_50m_admin_0_countries.geojson`, con nomi stabili (il rilascio si legge dai metadati MMDB). Da M1 (P6, ADR-043, ADR-070) il motore li legge con `maxminddb-golang/v2`: Kotlin li copia in `noBackupFilesDir/geo/` e chiama `LoadGeoDB` (la CI li scarica e li mette nell'APK di release, ADR-048). Lookup una volta per flusso all'apertura (≈ 0,4–0,6 µs), senza cache per IP: il lookup su file mappato costa meno di una cache (la cache per IP serve con city e plausibilità in M2, `ip_info`). Nessun lookup per indirizzi privati o speciali (`acc: "none"`). Su reti NAT64 si geolocalizza l'IPv4 incorporato in `64:ff9b::/96`. Il paese viene da `country.iso_code` (DB-IP Lite non ha `registered_country`); `ZZ` ("Undefined") vale `acc: "none"`. DB-IP tiene online solo il mese corrente e il precedente: il lock va aggiornato con `make geodata-update MONTH=YYYY-MM`.

## Punto di casa (senza GPS)
- Opzione A, default: GeoIP del proprio IP pubblico. Lo si ricava dall'indirizzo locale visto dal primo hop pubblico del traceroute oppure da una sonda esplicita su azione dell'utente. In mancanza, città impostata a mano.
- Opzione B: città scelta a mano da una lista offline.
- Con l'upstream WireGuard attivo il riferimento per la plausibilità diventa la **posizione del server VPN** (il suo endpoint geolocalizzato).

## RTT
- **Passivo**: tempo di connect TCP upstream (SYN → SYN/ACK) misurato dal dialer. Per ogni IP si conserva il minimo.
- **Attivo** (opzionale): TCP connect ripetuto alla porta del servizio, 3 campioni, solo su richiesta o con "auto" attivo.
- **Primo hop**: RTT verso il gateway o primo hop del traceroute, usato per sottrarre la latenza d'accesso (Wi-Fi o radio mobile, che può valere 10–40 ms).

## Algoritmo
```
v_fibra ≈ 200 km/ms  →  d_max(km) = RTT_eff_ms / 2 × 200 = RTT_eff_ms × 100
RTT_eff = max(0, RTT_min − RTT_primo_hop)
d_geo   = haversine(casa, posizione_GeoIP)
if RTT sconosciuto           → unknown
else if d_geo > d_max × 1.1  → implausible   (margine 10% per l'imprecisione di casa e del GeoIP)
else                         → plausible
```
Per `implausible`, la stima onesta è "entro *d_max* km da te": la mappa disegna il cerchio.

## Uso nella UI
- Badge sul flusso e sulla destinazione: ✅ plausibile, ❌ "La posizione dichiarata è impossibile: il server risponde in 6 ms, quindi è entro ~600 km da te (probabile anycast o CDN)", ❔ sconosciuto.
- Filtro "solo implausibili" sulla mappa.

## Criteri di accettazione
- [ ] Un resolver anycast globale risulta `implausible` se il GeoIP lo colloca lontano ma l'RTT è basso.
- [ ] Un server in Nord America da una rete italiana risulta `plausible` (RTT > 90 ms).
- [ ] Test unitari su haversine e sui casi limite (antimeridiano, poli, RTT 0).
