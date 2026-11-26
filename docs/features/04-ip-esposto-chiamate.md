# 04 — Rilevatore di IP esposto nelle chiamate

**Milestone**: M4 · **Agenti**: traffic-intel (regole), go-engine (STUN/UDP), android-app (avvisi)

## Obiettivo
Avvisare quando una chiamata stabilisce una connessione **diretta** con l'altra persona, che così può vedere il tuo indirizzo IP e da lì dedurre la tua posizione approssimativa. Indicare l'impostazione da cambiare.

## Contesto (verificato)
- **WhatsApp**: le chiamate 1:1 sono peer-to-peer di default. L'impostazione *Impostazioni → Privacy → Avanzate → Proteggi indirizzo IP nelle chiamate* le inoltra tramite i server WhatsApp. Le chiamate di gruppo passano già sempre dai server.
- **Telegram**: *Impostazioni → Privacy e sicurezza → Chiamate → Peer-to-peer* (Tutti / Contatti / Mai).
- **Signal**: inoltra già le chiamate dei non-contatti; *Impostazioni → Privacy → Avanzate → Inoltra sempre le chiamate* per tutte.
- Le voci di menu possono cambiare con gli aggiornamenti delle app: tenere i testi nella tabella `voip_apps` con la data di verifica.

## Logica
1. **Sessione di chiamata**: per un'app in `voip_apps`, un flusso UDP con più di 20 pacchetti al secondo per più di 5 s (media) oppure traffico STUN (magic cookie `0x2112A442`) indica una chiamata in corso.
2. Per ogni peer UDP della sessione:
   - se l'ASN appartiene all'insieme di ASN del servizio (es. Meta `AS32934` per WhatsApp; insiemi in `voip_apps`) → relay del servizio → OK;
   - se l'ASN è di un provider di relay noto per quell'app → OK;
   - altrimenti, se il peer riceve o invia flussi media → **peer diretto** → avviso.
3. Se la VPN upstream è attiva: l'IP esposto è quello del server VPN → l'avviso diventa `info` ("l'altra persona vede l'IP della tua VPN, non il tuo").
4. Deduplicazione: un avviso per sessione di chiamata.

## Avviso (esempio)
> **Chiamata WhatsApp diretta: l'altra persona può vedere il tuo IP**
> Alle 18:42 la chiamata si è collegata direttamente a un indirizzo in Italia (rete Vodafone), invece che tramite i server di WhatsApp. Il tuo IP rivela la tua città e il tuo operatore.
> **Cosa fare**: WhatsApp → Impostazioni → Privacy → Avanzate → attiva "Proteggi indirizzo IP nelle chiamate".

## Dati
`voip_apps.json`: `package`, `serviceAsns[]`, `relayAsns[]`, `settingPath` (IT/EN), `verifiedAt`, `source`.

## Criteri di accettazione
Vedi la checklist "Chiamate" in `TESTING.md`. Zero falsi positivi sulle chiamate di gruppo e con la protezione attiva.
