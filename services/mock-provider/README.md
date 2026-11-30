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

```bash
# depuis un conteneur du réseau Compose
curl -X POST mock-provider:8090/__control -H 'Content-Type: application/json' -d '{"mode":"down"}'
```

| Champ de `POST /__control` | Effet |
|----------------------------|-------|
| `mode: normal` | Fonctionnement nominal |
| `mode: down` | Répond `503` |
| `mode: hang` | Ne répond jamais |
| `mode: ack-then-hang` | Applique l'effet mais ne répond pas (réponse perdue) |
| `mode: refuse` | Refuse tout (`402`) |
| `mode: async` | Répond `202` à la préautorisation, puis envoie un webhook |
| `latencyMs` | Latence ajoutée à chaque appel |
| `failNext` | Nombre de prochaines requêtes en `503` |
| `dropCallbacksPercent` | Part des callbacks refusés à leur première livraison |

- `GET /__control` : configuration, compteurs d'effets, autorisations, virements et callbacks reçus.
- `POST /__control/reset` : remet tout à zéro.

## Remplacement temporaire d'Order

Tant que le service Order n'existe pas, le mock enregistre les callbacks reçus sur `POST /internal/orders/{id}/events` et répond `204`. Il suffit de donner `http://mock-provider:8090/internal/orders/{id}/events` comme `callbackUrl`.
