# 02 — GeoIP e plausibilità con la velocità della luce

**Milestone**: M1 (country/ASN), M2 (city, RTT, plausibilità) · **Agenti**: geo-map, go-engine

## Obiettivo
Dire **dove** si trova un server e **quanto è affidabile** questa informazione, smascherando le geolocalizzazioni sbagliate e gli anycast.

## Dati
DB-IP Lite country + ASN (nell'APK), city opzionale. Vedi `DATA_SOURCES.md`. Lookup nel motore, con cache.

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
