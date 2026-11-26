# 05 — Comportamento normale per app e anomalie

**Milestone**: M6 · **Agenti**: traffic-intel, android-app

## Obiettivo
Imparare il comportamento "normale" di ogni app e segnalare **solo** le deviazioni che contano per la privacy.

## Comportamento normale (per app, finestra mobile di 14 giorni)
- Insiemi: domini (eTLD+1), ASN, paesi.
- Istogramma orario (24 bucket) di byte su/giù, separato per schermo acceso/spento.
- EWMA giornaliero dell'upload a schermo spento.
- Rapporto upload/download.
- Periodo di apprendimento: 7 giorni dal primo flusso dell'app (o dopo un reset).

## Regole di anomalia (costanti in `AnomalyRules.kt`)
| ID | Regola | Gravità |
|---|---|---|
| A1 | Nuovo eTLD+1 dopo l'apprendimento | info (warn se è un tracker) |
| A2 | Nuovo paese fuori UE/SEE | warn |
| A3 | Upload a schermo spento > max(1 MB, 5× EWMA) nella giornata | warn |
| A4 | Attività tra 01:00 e 05:00 con byte > 3× la media di quella fascia | info |
| A5 | Rapporto up/down > 3 su una sessione > 500 KB | warn |
| A6 | Prima connessione in assoluto di un'app installata da più di 7 giorni | info: suggerisci di valutare il permesso Rete |
| A7 | App mai aperta in primo piano negli ultimi 7 giorni che genera traffico | warn: suggerisci di revocare il permesso Rete |

## Interazione
- "È normale" → aggiunge al comportamento normale.
- "Ignora questa regola per questa app".
- Le soglie si possono modificare nelle impostazioni avanzate.

## Criteri di accettazione
- [ ] Scenari sintetici: ogni regola scatta sul caso positivo e non sul negativo.
- [ ] Nessun avviso A1–A5 durante l'apprendimento.
- [ ] In una settimana d'uso normale, ≤ 5 avvisi `warn` (obiettivo da tarare).
