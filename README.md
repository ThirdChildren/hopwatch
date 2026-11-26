# HopWatch

**Network monitor for Android, built for GrapheneOS.** Shows which apps connect, to whom, and where the data travels, with a world map of destinations and hops. Everything stays on the phone: no root, no Google services.

> Status: design phase. The code is not written yet.

## What it does

- Captures every connection locally through an on-device VPN (`VpnService`), with no external server.
- For each connection: app, domain (DNS/SNI/QUIC), IP, port, bytes, timestamps, screen on/off.
- Offline GeoIP and ASN lookup, with a **speed-of-light plausibility check**.
- **World map** with arcs to destinations, **hop-by-hop routes**, IXPs and a replayable timeline.
- **Exposed IP warning** for peer-to-peer WhatsApp, Telegram and Signal calls.
- Per-app normal behavior with **anomaly alerts**, **domain diffs after app updates**, and summaries by **company and jurisdiction**.
- **Location access ↔ traffic** correlation (optional, via Shizuku).
- **WireGuard upstream**: monitoring and your personal VPN at the same time.
- **Reference snapshot** of a "clean" phone, compared over time.

## What it does NOT do

By design and by technical limits:

- It does not read end-to-end encrypted content; it only analyzes metadata (who, where, when, how much).
- It cannot see carrier calls and SMS (VoLTE), nor the location the carrier derives from cell towers.
- It cannot see GrapheneOS connectivity checks, which bypass the VPN.
- It cannot see traffic from other user profiles: install and start it in each profile you want to monitor.

## Privacy

- No data leaves the phone: no telemetry, analytics or remote crash reporting.
- No proprietary Google dependencies (no Play Services, Firebase, Google Maps).
- Anything that generates extra traffic (active traceroute, online map tiles, GeoIP updates) is off by default and runs only when you enable it.
- When the WireGuard upstream is active, direct probes are disabled so they cannot leak destinations outside the tunnel.

## Stack

Go network engine (gVisor netstack, wireguard-go) bound with gomobile; Kotlin app with Jetpack Compose, Room and MapLibre Native. Minimum Android 10 (API 29).

## Documentation

Design documents (product requirements, architecture, roadmap, feature specs, decision records) live in [`docs/`](docs/) and are currently written in Italian.

## License

[GPL-3.0-or-later](LICENSE).

Geographic data: IP Geolocation by [DB-IP](https://db-ip.com) (CC BY 4.0), [Natural Earth](https://www.naturalearthdata.com) (public domain).
