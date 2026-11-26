# 12 — MITM opzionale (disattivato di default)

**Milestone**: M9 (opzionale) · **Agenti**: go-engine, privacy-reviewer · **Decisione**: ADR-006

## Perché non è la base
- Da Android 7 le app non si fidano delle CA installate dall'utente, salvo opt-in dello sviluppatore.
- La CA di sistema richiede il root: incompatibile con GrapheneOS (verified boot).
- WhatsApp usa un trasporto proprio (Noise) con pinning e la cifratura E2E Signal: un MITM non estrae nulla.
- Una CA installata è un rischio in sé: chi ottiene la chiave privata può intercettare tutto.

## Dove ha senso
- Browser che permettono le CA utente (da verificare caso per caso).
- App di debug proprie (`networkSecurityConfig` con `user` trust anchors).
- App che non fanno pinning e si fidano delle CA utente (rare).

## Design (se implementato)
- Interruttore globale **off** e allowlist per app (solo le app scelte passano dal MITM).
- CA generata **sul dispositivo** (ECDSA P-256), chiave privata in Keystore non esportabile se possibile; certificato esportato solo per l'installazione come CA utente.
- MITM nel motore Go (`crypto/tls`, certificati foglia on-the-fly con cache); se l'handshake fallisce (pinning) → fallback trasparente al passthrough con l'etichetta "pinning rilevato".
- Visualizzazione: richieste HTTP (metodo, host, path, header, body troncato) solo per le app nell'allowlist.
- Procedura guidata di **rimozione** della CA.

## Criteri di accettazione
- [ ] Con l'interruttore off nessun handshake viene alterato (verifica con fingerprint del ClientHello).
- [ ] Un'app con pinning continua a funzionare (passthrough automatico).
- [ ] `privacy-reviewer` OK con un focus specifico su CA e chiavi.
