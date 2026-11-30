# E3 — Panne du prestataire de paiement (RES-1, RES-2), niveau service de paiement

- Date : 2026-11-30T15:17:33.705Z
- Environnement : stack Docker Compose locale (service de paiement, prestataire simulé, PostgreSQL), une réplique
- Charge : 10 paiements/s ; 10 s nominal, puis 300 s de panne `TIMEOUT` (le prestataire ne répond pas, délai client 3 s), puis retour automatique
- Portée : appels directs à `/internal/payments`. La version complète (pendant E2, à travers Order, avec la latence de recherche en parallèle) viendra quand Order existera.
- Résultat global : ✅ conforme

| Mesure | Attendu | Observé | |
|--------|---------|---------|-|
| Paiements acceptés (202) | 3100 | 3100 / 3100 | ✅ |
| Temps d'acceptation p95 pendant la panne | < 500 ms (aucun appel au prestataire dans la requête) | 28.8 ms (nominal : 32.6 ms) | ✅ |
| Paiements en attente au plus fort de la panne | en PENDING_PROVIDER ou REQUESTED, aucun refusé | {"AUTHORISED":99,"PENDING_PROVIDER":2939,"REQUESTED":62} | ✅ |
| Appels reçus par le prestataire pendant la panne | bien moins que les paiements créés : le disjoncteur coupe les appels (RES-2) | 54 appels pour 3000 paiements ; dernière minute de panne : 3 appels | ✅ |
| Reprise après le retour du prestataire | tous AUTHORISED en moins de 60 s (RES-1) | 55.9 s | ✅ |
| Paiements perdus | 0 | 0 | ✅ |
| Doubles autorisations (autorisations créées − paiements) | 0 | 0 | ✅ |

Appels cumulés reçus par le prestataire (un point toutes les 10 s) :

| t (s) | appels | autorisations |
|------:|-------:|--------------:|
| 1 | 8 | 8 |
| 11.1 | 100 | 99 |
| 21.2 | 127 | 99 |
| 31.3 | 127 | 99 |
| 41.4 | 127 | 99 |
| 51.5 | 130 | 99 |
| 61.6 | 130 | 99 |
| 71.7 | 130 | 99 |
| 81.8 | 133 | 99 |
| 91.9 | 133 | 99 |
| 101.9 | 133 | 99 |
| 112 | 136 | 99 |
| 122.1 | 136 | 99 |
| 132.2 | 136 | 99 |
| 142.3 | 136 | 99 |
| 152.4 | 139 | 99 |
| 162.5 | 139 | 99 |
| 172.6 | 139 | 99 |
| 182.7 | 142 | 99 |
| 192.8 | 142 | 99 |
| 202.9 | 142 | 99 |
| 213 | 145 | 99 |
| 223 | 145 | 99 |
| 233.1 | 145 | 99 |
| 243.2 | 145 | 99 |
| 253.3 | 148 | 99 |
| 263.4 | 148 | 99 |
| 273.5 | 148 | 99 |
| 283.6 | 151 | 99 |
| 293.7 | 151 | 99 |
| 303.8 | 151 | 99 |
| 313.9 | 154 | 99 |
| 324 | 154 | 99 |
| 334.1 | 154 | 99 |
| 344.1 | 157 | 102 |
| 354.1 | 691 | 636 |
| 364.2 | 1277 | 1222 |
| 374.3 | 1914 | 1859 |
| 384.3 | 2577 | 2522 |
| 394.3 | 3155 | 3100 |
