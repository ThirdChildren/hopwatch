# 10 — Upstream WireGuard

**Milestone**: M5 · **Agenti**: go-engine, android-app, privacy-reviewer

## Obiettivo
Android consente una sola VPN attiva. HopWatch integra un client WireGuard per inoltrare il traffico catturato al provider VPN dell'utente (Mullvad, Proton, IVPN, server proprio…), così si hanno **monitoraggio e VPN insieme**.

## Design
- Import: file `.conf` (SAF) o QR code (scanner locale, senza ML Kit: per esempio la libreria zxing).
- Chiave privata cifrata con Android Keystore; mai nei log.
- Motore: `wireguard-go` con `tun/netstack` → `*netstack.Net`; `WireGuardDialer.Dial` usa `Net.DialContext`. Il socket UDP del bind WireGuard va protetto (`Protect(fd)`).
- DNS: con l'upstream attivo, il DNS va al server DNS della config WireGuard **dentro il tunnel**.
- Cambio a caldo diretto ↔ WireGuard: le nuove connessioni usano il nuovo dialer, le vecchie si chiudono in modo naturale (opzione "chiudi tutte").
- Riconnessione al cambio di rete (`OnNetworkChanged`), con un keepalive configurabile.

## Interazioni con le altre funzioni
- **Sonde**: vietate di default (rivelerebbero le destinazioni all'ISP fuori dal tunnel). Opt-in "Consenti sonde dirette anche con la VPN" con un avviso esplicito.
- **Plausibilità**: il riferimento diventa la posizione del server VPN.
- **Chiamate (04)**: l'IP esposto è quello della VPN → l'avviso scende a `info`.
- **Mappa**: l'arco casa → server VPN, poi archi server VPN → destinazioni (stile "tunnel").

## Criteri di accettazione
Vedi la checklist "WireGuard" in `TESTING.md`. In più:
- [ ] Nessuna fuga DNS fuori dal tunnel (verifica con cattura esterna).
- [ ] La chiave privata non compare in log, export o backup.
