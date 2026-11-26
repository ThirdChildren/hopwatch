# 09 — "Cosa vede l'operatore" (sperimentale)

**Milestone**: M8 · **Agenti**: traffic-intel, go-engine

## Obiettivo
Mostrare che anche senza leggere i contenuti, **dimensioni e tempi** dei pacchetti cifrati rivelano l'attività: messaggio, foto, nota vocale, posizione condivisa, chiamata. Scopo educativo: capire cosa può dedurre un osservatore di rete, come l'ISP.

## Design
- Il motore espone, per i flussi delle app in `voip_apps`/messaggistica, una serie compatta di (Δt, direzione, dimensione) per i burst (aggregata, non per pacchetto, oltre un certo volume).
- **Modalità etichetta**: l'utente preme "Sto per inviare: [messaggio | foto | vocale | posizione | chiamata]" e compie l'azione; l'app registra la firma del burst risultante **solo localmente**.
- Classificatore semplice (k-NN su feature come byte totali su/giù, durata, numero di pacchetti, picco) addestrato sulle etichette locali.
- UI: timeline "Inferenze" con l'etichetta e la confidenza; avviso che è un'ipotesi.

## Privacy
- Le firme restano sul dispositivo. Nessun modello pre-addestrato scaricato.
- La funzione è disattivata di default.

## Criteri di accettazione
- [ ] Con almeno 10 etichette per classe, l'accuratezza su un set di test locale viene mostrata all'utente in modo onesto (anche se bassa).
