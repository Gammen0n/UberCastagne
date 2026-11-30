# Prestataire de paiement simulé

Système externe simulé, utilisé pour le développement et les tests de résilience. Il garde tout en mémoire : un redémarrage efface son état.

## Contrat

Chaque `POST` exige un en-tête `Idempotency-Key`. La même clé renvoie toujours la même réponse, sans second effet.

| Méthode et chemin | Corps | Succès |
|-------------------|-------|--------|
| `POST /v1/authorisations` | `amount`, `currency`, `paymentToken`, `reference` | `201` `{id, status, expiresAt}` |
| `POST /v1/authorisations/{id}/renew` | — | `200` avec le nouvel `expiresAt` |
| `POST /v1/authorisations/{id}/capture` | `amount` | `200` |
| `POST /v1/authorisations/{id}/cancel` | — | `200` |
| `POST /v1/authorisations/{id}/refund` | `amount` | `200` |
| `POST /v1/transfers` | `amount`, `currency`, `beneficiaryType`, `beneficiaryId`, `reference` | `201` `{id, status}` |

Sens des réponses pour le service Payment :

| Réponse | Sens | Réaction |
|---------|------|----------|
| `2xx` (sauf `202`) | Effet réalisé | L'opération est terminée |
| `202` | Résultat à venir par webhook | Nouvelle demande plus tard, avec la même clé |
| `4xx` (sauf `429`) `{code, message}` | Refus définitif | L'opération échoue, Order est prévenu |
| `429`, `5xx`, délai dépassé | Résultat inconnu | Nouvelle tentative avec la même clé |

Le jeton `tok_refused` est toujours refusé.

### Webhook

`POST /webhooks/provider` sur Payment, en mode `async`. Le corps contient `id`, `type` (`authorisation.authorised` ou `authorisation.refused`), `idempotencyKey`, et selon le cas `authorisationId` et `expiresAt` ou `code` et `message`.

L'en-tête `X-Provider-Signature: t=<epoch>,v1=<hex>` porte le HMAC-SHA256 de `<t>.<corps>`, calculé avec `PROVIDER_WEBHOOK_SECRET`.

## Injection de pannes

API de contrôle du guide d'implémentation (section 7.1). Depuis la machine hôte, le mock répond sur `127.0.0.1:8090` (`MOCK_PROVIDER_HOST_PORT`).

```bash
# Fournisseur en panne pendant 5 minutes, puis retour automatique à la normale (expérience E3)
curl -X POST 127.0.0.1:8090/control/faults -H 'Content-Type: application/json' \
  -d '{"mode":"TIMEOUT","durationSec":300}'
```

| Champ de `POST /control/faults` | Effet |
|---------------------------------|-------|
| `mode: NONE` | Fonctionnement nominal |
| `mode: ERROR_503` | Répond `503` |
| `mode: TIMEOUT` | Ne répond jamais : le client tombe sur son délai |
| `mode: TIMEOUT_AFTER_SUCCESS` | Applique l'effet mais ne répond pas (réponse perdue, scénario d'ADR-07) |
| `mode: REFUSE` | Refuse tout (`402`) |
| `mode: ASYNC` | Répond `202` à la préautorisation, puis envoie un webhook signé |
| `latencyMs` | Latence ajoutée à chaque appel |
| `durationSec` | Durée de la panne : ensuite, retour à `NONE` sans latence |
| `failNext` | Nombre de prochaines requêtes en `503` |
| `dropCallbacksPercent` | Part des callbacks refusés à leur première livraison |

| Autre endpoint | Rôle |
|----------------|------|
| `GET /control/faults` | Pannes en cours et heure de fin (`endsAt`) |
| `GET /control/stats` | Appels reçus et autorisations réellement créées (preuve pour E3 et E8) |
| `GET /control` | Tout l'état : pannes, compteurs, autorisations, virements, callbacks reçus |
| `POST /control/reset` | Remet tout à zéro |

Le secret de signature des webhooks est lu dans `/run/secrets/PROVIDER_WEBHOOK_SECRET`, ou à défaut dans la variable d'environnement du même nom.

## Remplacement temporaire d'Order

Tant que le service Order n'existe pas, le mock enregistre les callbacks reçus sur `POST /internal/orders/{id}/events` et répond `204`. Il suffit de donner `http://mock-provider:8090/internal/orders/{id}/events` comme `callbackUrl`.
