# Expériences du service de paiement

Scripts Node (version 20 ou plus, sans dépendance) des expériences E3 et E8 du dossier d'architecture (§6), au niveau du service de paiement : ils appellent directement `/internal/payments`, comme le ferait Order. Les versions complètes, à travers `POST /api/v1/orders`, viendront quand Order existera.

Chaque exécution écrit ses mesures dans `docs/results/<expérience>-<date>.md` (tableau attendu et observé) et `.json` (données brutes), et se termine en erreur si une mesure n'est pas conforme.

## Préparer l'environnement

Une stack isolée, pour ne pas toucher à la stack de développement :

```bash
export COMPOSE_ENV_FILES=.env.example POSTGRES_HOST_PORT=55432 PAYMENT_HOST_PORT=58084 MOCK_PROVIDER_HOST_PORT=58090
docker compose -p uc-exp up -d --build --wait postgres payment mock-provider
export ENV_FILE=.env.example PAYMENT_URL=http://127.0.0.1:58084 PROVIDER_URL=http://127.0.0.1:58090
```

Sans ces variables, les scripts lisent le `.env` de la racine et visent la stack de développement (ports 8084 et 8090).

À la fin : `docker compose -p uc-exp down -v`.

## E8 — Idempotence (SEC-3)

```bash
node tests/experiments/payment/e8-idempotency.mjs
```

Rejoue la création d'un paiement 10 fois avec la même clé (5 à la suite, 5 en parallèle), puis avec un autre corps, puis avec une autre clé pour la même commande, et la capture 5 fois en parallèle. Attendu : réponses identiques à l'octet près, 422 pour un autre corps, 409 pour une seconde clé (BR-10), une seule autorisation et une seule capture chez le prestataire.

Variable : `E8_REPLAYS` (5).

La première exécution a trouvé un écart : le rejeu renvoyait le même contenu JSON mais pas le même texte, car la réponse était stockée en `jsonb` (clés réordonnées). Corrigé par la migration `V5__idempotency_response_as_text.sql`, et le test d'intégration compare désormais le texte brut.

## E3 — Panne du prestataire (RES-1, RES-2)

```bash
node tests/experiments/payment/e3-provider-outage.mjs
```

10 paiements par seconde : 10 s en fonctionnement normal, puis 5 minutes pendant lesquelles le prestataire ne répond plus (`TIMEOUT`, délai client de 3 s), puis retour automatique du prestataire (`durationSec`). Mesures : paiements acceptés et temps d'acceptation pendant la panne, statuts au plus fort de la panne, appels reçus par le prestataire (arrêtés par le disjoncteur), délai de reprise, paiements perdus, doubles autorisations.

Variables : `E3_RATE` (10), `E3_WARMUP_SEC` (10), `E3_OUTAGE_SEC` (300), `E3_RECOVERY_LIMIT_SEC` (120). Une panne courte, par exemple `E3_OUTAGE_SEC=20`, suffit pour vérifier le script.
