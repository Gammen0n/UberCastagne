# Service Payment

Adaptateur entre la plateforme et le prestataire de paiement externe : préautorisation, renouvellement, capture, libération, remboursement et versements. Seul Order l'appelle, sur des endpoints internes jamais routés par la gateway. Il ne stocke aucune donnée de carte, seulement les références du prestataire (SEC-6).

Contrat : [openapi/payment.yaml](../../openapi/payment.yaml). Prestataire simulé : [services/mock-provider](../mock-provider/README.md).

## Organisation du code

```
src/main/java/com/ubercastagne/payment/
├── api/            contrôleurs HTTP et DTO
├── domain/         Payment, Payout, Operation et leurs états
├── service/        règles métier (PaymentService), résultats du prestataire, webhook
├── persistence/    accès SQL (JdbcClient)
├── job/            worker des appels au prestataire, renouvellements, purge
├── provider/       client HTTP du prestataire
├── config/         propriétés, sécurité, jetons de service
└── common/         mécanismes techniques, sans métier (futur platform-commons) :
                    erreurs problem+json, corrélation et traceparent, idempotence, outbox, backoff
src/main/resources/db/migration/   migrations Flyway (V1__init.sql, V2__…)
```

## Lancer

```bash
# Dans la stack, depuis la racine du dépôt
docker compose up -d --build --wait postgres payment mock-provider
```

| Port | Rôle | Exposé |
|------|------|--------|
| 8080 | API interne et webhook du prestataire | `127.0.0.1:8084` sur l'hôte, pour le développement |
| 8081 | Actuator : `/actuator/health/{liveness,readiness}`, `/actuator/prometheus` | non |

Le schéma est créé et mis à jour par Flyway au démarrage. On ne modifie jamais une migration appliquée : un changement passe par une nouvelle migration, additive tant que l'ancienne version doit pouvoir tourner (mise à jour et retour arrière, étape 13 du guide).

## Tests

Sous Windows, lancer Maven depuis Git Bash avec `sh ./mvnw` : `mvnw.cmd` échoue si le chemin du profil utilisateur contient un espace.

| Niveau | Commande (dans `services/payment`) | Docker | Durée |
|--------|------------------------------------|--------|-------|
| Unitaires (`*Test`) | `sh ./mvnw test` | non | ~30 s |
| Unitaires + intégration (`*IT`) | `sh ./mvnw verify` | oui | ~2 min |
| Régression seulement | `sh ./mvnw verify -Dgroups=regression` | oui | ~35 s |
| Bout en bout, sur la stack lancée | `node tests/e2e/payment-smoke.mjs` (depuis la racine) | stack | ~5 s |
| Expériences de charge et de panne | voir [tests/experiments/payment](../../tests/experiments/payment/README.md) | stack | 1 à 7 min |

### Unitaires : règles et logique, sans base ni réseau

| Classe | Ce qui est vérifié |
|--------|--------------------|
| `PaymentServiceTest` | Règles métier avec dépendances simulées (Mockito) : création (hôte de callback autorisé, montant, un paiement par commande, BR-10), capture, libération (préautorisation jamais envoyée, incertaine, refusée, déjà libérée), remboursement, versements (somme des parts BR-9, bénéficiaire unique, part `PLATFORM`, devise), nouvelle carte, relance des versements |
| `OperationOutcomesTest` | Effet de chaque réponse du prestataire sur le paiement et callback envoyé à Order : autorisé, refusé, en attente, indisponible (callback `PENDING` après 3 échecs, une seule fois), disjoncteur ouvert, capture, libération, nouvelle carte, annulation, versements |
| `WebhookServiceTest` | Signature HMAC-SHA256 (bon secret, corps modifié, message trop ancien ou futur, en-tête absent ou mal formé), doublons, type inconnu, opération d'un autre type |
| `ProviderClientTest` | Lecture des réponses du prestataire sur un serveur HTTP local : résultat, `202`, refus (`4xx`), inconnu (`5xx`, `429`, réponse illisible, délai dépassé, prestataire injoignable) ; en-têtes `Idempotency-Key`, `X-Correlation-Id`, `traceparent` ; chemins appelés |
| `DtosValidationTest` | Contraintes des requêtes (champs obligatoires, devise, longueurs, 1 à 10 parts) |
| `TraceParentTest`, `CorrelationTest` | Format W3C `traceparent`, nouvelle trace si l'en-tête est invalide, identifiants dans les journaux |
| `OperationWorkerDelayTest` | Délai d'une opération refusée par le disjoncteur ouvert (régression d'E3) |
| `BackoffTest` | Backoff exponentiel plafonné avec aléa |
| `ContractTest` | Le contrôle de contrat rejette bien une réponse non conforme |

### Intégration : PostgreSQL réel (Testcontainers)

| Classe | Ce qui est vérifié |
|--------|--------------------|
| `PaymentFlowIT` | Le service entier, avec un faux prestataire et un faux Order sur de vraies sockets : cycle de vie, idempotence, concurrence, pannes, disjoncteur, webhook, callbacks, reprises, traceparent, sécurité, ports et métriques. **Chaque réponse est vérifiée contre `openapi/payment.yaml`** (test de contrat, environ 420 réponses) |
| `MockProviderIT` | Le service contre le vrai prestataire simulé, construit depuis son Dockerfile : réponse perdue (`TIMEOUT_AFTER_SUCCESS`, une seule autorisation, ADR-07), panne temporaire (`ERROR_503`, reprise) |
| `RepositoryIT` | Le SQL : deux workers ne prennent jamais la même opération (`SKIP LOCKED`), bail, ordre des opérations d'un paiement, index uniques (un paiement par commande, un versement par bénéficiaire y compris `PLATFORM`), sélection des renouvellements |
| `MigrationIT` | Migrations Flyway depuis une base vide et d'une version à l'autre, tables attendues, aucune colonne de carte (SEC-6) |

### Régression : un test par défaut déjà trouvé (`@Tag("regression")`)

| Défaut | Trouvé par | Test |
|--------|-----------|------|
| Le rejeu idempotent renvoyait le même JSON mais pas le même texte (stockage `jsonb`) | E8, 30/11/2026 | `PaymentFlowIT.sameKeyAndBodyReplays…`, `MigrationIT.storedResponsesSurvive…`, `MigrationIT.aTextResponseIsStored…` |
| Après une panne, la file repartait sur 30 s de plus (reprise en 69 s, RES-1 non respecté) | E3, 30/11/2026 | `OperationWorkerDelayTest` |
| V3 utilisait de nouvelles valeurs d'énumération dans la transaction qui les ajoute | migration, 30/11/2026 | `MigrationIT.anExistingDatabaseUpgradesStepByStep` |

Un nouveau défaut se corrige avec un test qui le reproduit, étiqueté `regression` et ajouté à ce tableau.

## Configuration

Les secrets sont lus dans `/run/secrets/<NOM>` (Docker secrets, via `spring.config.import: configtree`), ou à défaut dans la variable d'environnement du même nom. Le compose les tire du `.env` de la racine (modèle : `.env.example`) et les monte en fichiers : ils n'apparaissent pas dans `docker inspect`.

| Nom | Contenu |
|-----|---------|
| `PAYMENT_DB_PASSWORD` | Mot de passe du rôle `payment_svc` |
| `SERVICE_JWT_SECRET` | Clé HS256 des jetons de service (provisoire, voir les écarts) |
| `PROVIDER_WEBHOOK_SECRET` | Clé HMAC des webhooks du prestataire, partagée avec le mock |

Autres variables : `PGHOST`, `PGPORT`, `PROVIDER_BASE_URL`, `CALLBACK_ALLOWED_HOSTS` (hôtes autorisés pour les `callbackUrl`). Les délais, le backoff et le disjoncteur sont dans [application.yaml](src/main/resources/application.yaml).

## Observabilité

- Journaux JSON (format ECS) sur la sortie standard ; chaque ligne porte `correlationId`, `traceId`, `traceparent` et, quand il est connu, `orderId`.
- `X-Correlation-Id` et `traceparent` (W3C) sont repris de l'appelant ou créés, stockés avec les opérations et les callbacks, et renvoyés au prestataire et à Order. Chaque appel sortant garde l'identifiant de trace avec un span qui lui est propre.
- Métriques utilisées par les tableaux de bord et les alertes : `outbox_pending`, `callback_dead_total`, `resilience4j_circuitbreaker_state{name="provider"}`, `resilience4j_bulkhead_available_concurrent_calls{name="provider"}`. Un test vérifie leur présence.

## Écarts avec le guide d'implémentation et le dossier v3

À reporter dans l'historique du dossier d'architecture.

| Sujet | Guide ou dossier | Implémentation | Raison |
|-------|------------------|----------------|--------|
| Nouvelles tentatives vers le prestataire | Resilience4j Retry, 3 tentatives dans l'appel (guide 7.4) | File durable `provider_operations` traitée par un worker : backoff 1 s, 2 s, 4 s… plafonné à 30 s, même clé d'idempotence à chaque tentative ; une opération refusée par le disjoncteur ouvert attend la fin de sa période d'ouverture, pour que toute la file reparte dès le retour du prestataire (E3 : reprise en 52 s pour 3 000 paiements en attente) ; passage en `PENDING_PROVIDER` et callback `PENDING` après 3 échecs | Aucun thread ne reste bloqué pendant une panne, et une tentative survit à un redémarrage du service |
| Disjoncteur | `minimum-number-of-calls: 10` (guide 7.4) | 20 | Aligné sur le dossier (§4 et ADR-08 : « 50 % d'échecs sur 20 appels ») |
| Issues des callbacks | `ACCEPTED` / `DECLINED` (guide 7.3) | `AUTHORISED`, `REFUSED`, `PENDING`, `CAPTURED`, `RELEASED`, `REFUNDED`, `PAID_OUT`, `FAILED` | Noms du dossier (séquence 1, schéma `Payment`) ; contrat dans `openapi/payment.yaml`. Order doit utiliser ces valeurs |
| Issue `PENDING` | à déclarer dans `common.yaml` | déclarée dans `openapi/payment.yaml` | `common.yaml` n'existe pas encore |
| Jetons de service | Keycloak, client credentials, rôles dans `realm_access.roles` | Jeton HS256 signé avec `SERVICE_JWT_SECRET`, rôles dans `roles` | Provisoire, en attendant le fournisseur d'identité : Keycloak (ADR-05, contrat commun) ou Zitadel (frontend de `dev`), encore à confirmer par l'équipe (docs/architecture-cible.md). Les jetons de service viendront de ce fournisseur (client credentials), validés par JWKS |
| Migrations | `db/migrations` appliquées par le service `migrate` (convention du dépôt) | Flyway dans le service, base `payment` exclue de `migrate` | Le guide (étape 3) place les migrations dans chaque service ; le service reste déployable seul |
| Accès aux données | Spring Data JPA, `ddl-auto: validate` | JdbcClient et SQL explicite | Verrous (`FOR UPDATE SKIP LOCKED`), types énumérés PostgreSQL et requêtes de réservation plus lisibles en SQL |
| Format des journaux | `logstash` | `ecs` | Les deux sont du JSON structuré lisible par Loki |
| Webhook du prestataire | tout événement | seulement `authorisation.authorised` et `authorisation.refused` | Seule la préautorisation peut répondre de façon asynchrone (`202`) ; les autres opérations sont rejouées avec leur clé |
| API de contrôle du mock | `/control/faults`, `/control/stats` | identique, plus le mode `ASYNC`, `failNext` et `dropCallbacksPercent` | Le mock sert aussi aux scénarios webhook et callbacks perdus (E6) |
| Callbacks sans Order | — | Le mock enregistre les callbacks sur `/internal/orders/{id}/events` | Order n'existe pas encore ; `CALLBACK_ALLOWED_HOSTS` inclut `mock-provider` en attendant |

## Cas de reprise

- **Renouvellement refusé** : Order reçoit `PREAUTH_RENEWAL / REFUSED`, et le paiement garde son autorisation actuelle sans retenter la même carte. `POST /internal/payments/{id}/payment-method` avec `{"paymentToken": "..."}` préautorise une nouvelle carte (opération `REAUTHORISE`). En cas de succès, Order reçoit `PREAUTH_RENEWAL / AUTHORISED`, les renouvellements et la capture utilisent la nouvelle autorisation, et l'ancienne est annulée chez le prestataire (opération `VOID`). En cas de refus, une autre carte peut être essayée. C'est Order qui fait respecter le délai de 24 h du dossier, en libérant le paiement à son échéance.
- **Versement refusé** : Order reçoit `PAYOUT / FAILED` et le paiement reste `CAPTURED`. `POST /internal/payments/{id}/payouts/retry` renvoie les versements refusés, chacun sous une nouvelle clé (un refus n'a eu aucun effet chez le prestataire). Le résultat arrive de nouveau sur l'étape `PAYOUT`.

## Pas encore fait

- Jetons de service émis par le fournisseur d'identité retenu, Keycloak ou Zitadel (voir les écarts).
- Image et conteneur du paiement dans le déploiement de production (`infra/service-images.json`, `infra/compose.production.yaml`).
