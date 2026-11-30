# E3 — Panne du prestataire de paiement (RES-1, RES-2), niveau service de paiement

- Date : 2026-11-30T15:46:47.125Z
- Environnement : stack Docker Compose locale (service de paiement, prestataire simulé, PostgreSQL), une réplique
- Charge : 10 paiements/s ; 10 s nominal, puis 300 s de panne `TIMEOUT` (le prestataire ne répond pas, délai client 3 s), puis retour automatique
- Portée : appels directs à `/internal/payments`. La version complète (pendant E2, à travers Order, avec la latence de recherche en parallèle) viendra quand Order existera.
- Résultat global : ❌ NON conforme

| Mesure | Attendu | Observé | |
|--------|---------|---------|-|
| Paiements acceptés (202) | 3100 | 3100 / 3100 | ✅ |
| Temps d'acceptation p95 pendant la panne | < 500 ms (aucun appel au prestataire dans la requête) | 30.2 ms (nominal : 45.3 ms) | ✅ |
| Paiements en attente au plus fort de la panne | en PENDING_PROVIDER ou REQUESTED, aucun refusé | {"AUTHORISED":100,"PENDING_PROVIDER":3000} | ✅ |
| Appels reçus par le prestataire pendant la panne | bien moins que les paiements créés : le disjoncteur coupe les appels (RES-2) | 56 appels pour 3000 paiements ; dernière minute de panne : 6 appels | ✅ |
| Reprise des appels après le retour du prestataire | ≤ 35 s (le disjoncteur reste ouvert 30 s au plus, ADR-08) | 31.3 s | ✅ |
| Tous les paiements autorisés après le retour du prestataire | < 60 s (RES-1) | 69 s | ❌ |
| Paiements perdus | 0 | 0 | ✅ |
| Doubles autorisations (autorisations créées − paiements) | 0 | 0 | ✅ |

Appels cumulés reçus par le prestataire (un point toutes les 10 s) :

| t (s) | appels | autorisations |
|------:|-------:|--------------:|
| 1 | 7 | 7 |
| 11.1 | 100 | 100 |
| 21.2 | 129 | 100 |
| 31.4 | 129 | 100 |
| 41.5 | 129 | 100 |
| 51.6 | 132 | 100 |
| 61.7 | 132 | 100 |
| 71.8 | 132 | 100 |
| 81.8 | 135 | 100 |
| 91.9 | 135 | 100 |
| 102 | 135 | 100 |
| 112.1 | 138 | 100 |
| 122.1 | 138 | 100 |
| 132.3 | 138 | 100 |
| 142.4 | 138 | 100 |
| 152.4 | 141 | 100 |
| 162.6 | 141 | 100 |
| 172.7 | 141 | 100 |
| 182.7 | 144 | 100 |
| 192.8 | 144 | 100 |
| 202.9 | 144 | 100 |
| 213 | 147 | 100 |
| 223.2 | 147 | 100 |
| 233.3 | 147 | 100 |
| 243.4 | 147 | 100 |
| 253.5 | 150 | 100 |
| 263.6 | 150 | 100 |
| 273.7 | 150 | 100 |
| 283.7 | 153 | 100 |
| 293.9 | 153 | 100 |
| 303.9 | 153 | 100 |
| 314 | 156 | 100 |
| 324.1 | 156 | 100 |
| 334.2 | 156 | 100 |
| 344.3 | 283 | 227 |
| 354.3 | 1240 | 1184 |
| 364.4 | 2297 | 2241 |
| 374.4 | 3080 | 3024 |
