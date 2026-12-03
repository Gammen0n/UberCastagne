# Architecture cible UberCastagne

UberCastagne est un projet d’étude sur la coordination d’une commande entre plusieurs services. Le MVP couvre les prestations supervisées **Duel** et **Show**, du devis au résultat et aux versements. L’architecture cible s’appuie sur quatre services métier autonomes, un frontend React, une passerelle HTTP et une instance PostgreSQL partagée avec une base par service. [Document d’architecture v3, sections 1 et 2 et ADR-01 à ADR-04](https://drive.google.com/file/d/1QqvzIc0qrxEqIRW3aRUQvhejImoBgDzo/view)

## Services métier

| Service | Responsabilité | Base et rôle PostgreSQL |
| --- | --- | --- |
| **Order** | Calcule le devis complet, enregistre la commande, orchestre les étapes et leurs compensations, tient la chronologie, enregistre le résultat et demande les versements. | `orders` · `orders_svc` |
| **Fighter Catalogue** | Gère les profils, les validations, les tarifs, les disponibilités, les demandes de réservation et les avis des prestations terminées. | `catalogue` · `catalogue_svc` |
| **Venues** | Gère les salles, les créneaux et leur disponibilité. Crée, confirme, expire ou libère les réservations temporaires. | `venues` · `venues_svc` |
| **Payment** | Adapte le prestataire de paiement. Gère les préautorisations et leur renouvellement, les captures, les libérations, les remboursements et les versements. | `payment` · `payment_svc` |

Les quatre services métier utilisent **Java 21 et Spring Boot 3.5**. Chacun a son propre build, sa propre image OCI, ses migrations et ses contrôles de santé. Seul le service propriétaire accède à sa base avec ses propres identifiants. Les références à des ressources d’un autre service restent des identifiants et les échanges passent par les API. Une bibliothèque commune peut fournir les contrats et conventions techniques, selon les besoins des services.

Le MVP attribue l’arbitre à partir d’une liste détenue par Order et simule l’assurance dans Order. Payment utilise un faux prestataire pour la démonstration et les tests de panne. Le client suit sa commande en interrogeant Order périodiquement. [SAD, sections 1.2, 2.2 et 2.5](https://drive.google.com/file/d/1QqvzIc0qrxEqIRW3aRUQvhejImoBgDzo/view)

## Communications et commande

```mermaid
flowchart LR
    C["Navigateur React"] -->|"HTTPS · /api/v1"| G["Passerelle Traefik"]
    G --> O["Order"]
    G --> F["Fighter Catalogue"]
    G --> V["Venues"]
    O -->|"Devis et demandes"| F
    O -->|"Devis et réservations"| V
    O -->|"Demandes de paiement"| P["Payment"]
    F -->|"Callbacks"| O
    P -->|"Callbacks"| O
    P --> PSP["Prestataire de paiement simulé"]
```

Les lectures et devis utilisent HTTP synchrone avec des délais bornés. Une mutation longue est persistée avant la réponse `202 Accepted`. Le participant fournit une URL de statut et livre ensuite le résultat par callback HTTP. Venues renvoie `201 Created` pour un hold dont l’issue est connue immédiatement. Les contrats sont décrits en OpenAPI 3.1. Les montants utilisent des centimes entiers et les erreurs suivent `application/problem+json`. [Contrats OpenAPI](https://drive.google.com/drive/folders/1WWprSkYxKSm_DSllJK_KNlRuAaS1QfWl)

1. Order vérifie la demande, lit les devis Catalogue et Venues, calcule le montant total et crée la commande. Duel requiert un combattant et Show en requiert deux distincts.
2. Catalogue recueille les acceptations sous **24 h**. Pour Show, les deux demandes partent en parallèle. Si une demande échoue ou expire, Order libère la réservation de l’autre combattant lorsqu’elle a été acquise.
3. Après les acceptations, Order réserve le créneau auprès de Venues pour **72 h au plus**, affecte l’arbitre, valide l’étape d’assurance simulée et demande la préautorisation à Payment. Il confirme le hold après autorisation.
4. Order déclenche la capture **48 h avant** la prestation. Une annulation au moins 48 h avant donne droit à un remboursement intégral. En deçà, une annulation par le client donne lieu à zéro remboursement. Un retrait ou une absence du combattant, ou une annulation imputable à la plateforme, donne droit à un remboursement intégral selon BR-8. Les versements sont déclenchés après l’enregistrement du résultat par l’arbitre affecté.
5. Order conserve le statut et la raison de chaque étape, réconcilie les réponses manquantes via les URL de statut et compense les opérations déjà effectuées en ordre inverse lorsque la saga échoue.

Chaque mutation et compensation rejouable porte une clé d’idempotence. Pendant la rétention prévue de sept jours, le même corps et la même clé renvoient le résultat enregistré et un corps différent renvoie 422. Catalogue et Payment enregistrent les callbacks dans une outbox transactionnelle. Order acquitte un callback après persistance, déduplique par identifiant d’événement et suit la séquence par commande et étape. Une panne temporaire du prestataire laisse la commande en `PAYMENT_PENDING` jusqu’à la reprise ou à l’échéance applicable. Payment applique Resilience4j aux appels du prestataire avec timeouts, retries bornés, circuit breaker et limitation de concurrence. [SAD, sections 2.4 et 3 et ADR-06 à ADR-08](https://drive.google.com/file/d/1QqvzIc0qrxEqIRW3aRUQvhejImoBgDzo/view) · [Séquences techniques](https://drive.google.com/drive/folders/1YXyTmOfaNJaAr0On0NHwaUYTC13AvCY_)

## Identité et accès

- Le frontend utilise OIDC avec Authorization Code et PKCE. Les services techniques s’authentifient avec des clients distincts via le flux client credentials.
- La passerelle route les API publiques versionnées sous `/api/v1` et applique la limitation de débit. Chaque service valide le JWT et applique les rôles et les règles de propriété. La création d’une commande exige un client dont l’âge a été vérifié. Le claim `sub` relie l’identité aux données applicatives.
- Les routes `/internal` restent dans le réseau backend. Le webhook du prestataire utilise un canal dédié avec signature HMAC-SHA256 et déduplication. Payment conserve les références opaques du prestataire. Les secrets sont injectés à l’exécution et conservés hors du dépôt et des images.

**Zitadel est le fournisseur d’identité retenu.** Le frontend utilise l’instance et le client OIDC déjà configurés. Les API privées doivent valider l’émetteur, l’audience et la signature des jetons Zitadel, puis appliquer le mapping des rôles et, pour Order, de `age_verified`. La décision doit être reportée dans l’ADR-05 et le contrat OpenAPI commun, qui citent encore Keycloak. Payment utilise provisoirement ses jetons de service HS256. [Configuration du frontend de production](../infra/frontend.production.env) · [ADR-05](https://drive.google.com/file/d/1QqvzIc0qrxEqIRW3aRUQvhejImoBgDzo/view) · [Contrat commun](https://drive.google.com/file/d/1DxR0_5n9E21_KgC5hOz_Xhv9kHIu_ix6/view)

## Déploiement

La démonstration utilise Docker Compose sur un hôte Debian. La cible comporte deux réplicas d’Order et de Catalogue, et un réplica de Venues et de Payment. Les services s’adressent par nom DNS Compose. Spring Boot Actuator expose la liveness et la readiness sur le réseau privé. La passerelle dirige le trafic vers les réplicas prêts. Les données persistantes appartiennent aux volumes, indépendamment des conteneurs.

| Réseau | Usage |
| --- | --- |
| `edge` | Entrée HTTPS, frontend, authentification et interfaces d’administration autorisées. |
| `backend` | Passerelle, API privées, échanges entre services et collecte des métriques. |
| `data` | PostgreSQL et ses clients autorisés. |
| `external` | Payment et prestataire de paiement simulé. |

Sur le VPS OVH, Caddy assure déjà l’entrée publique de VRChat Stream sur les ports **80 et 443**. La configuration UberCastagne prévoit **8080** pour l’accès transitoire par IP. Après raccordement du domaine UberCastagne, son entrée HTTPS sur le VPS passe par Caddy vers la passerelle UberCastagne, avec les services métier et PostgreSQL sur les réseaux privés. [SAD, sections 2.3 et 4](https://drive.google.com/file/d/1QqvzIc0qrxEqIRW3aRUQvhejImoBgDzo/view) · [Compose de production](../infra/compose.production.yaml)

Traefik route `/api/v1/fighters` vers Catalogue et `/api/v1/venues` vers Venues. Les deux services Spring Boot servent chacun leurs lectures publiques et les chemins historiques utilisés par React. Le service Compose `migrate` applique encore leurs migrations SQL et leurs données de démonstration. La route publique d’Order sera déclarée avec son service. Payment et son webhook restent accessibles sur les réseaux privés. [Routes Traefik](../infra/traefik/routes.yaml)

- **CI vers `dev`** · Exécuter les validations de configuration, les suites de tests et les contrôles d’intégration avant fusion. Le statut défini dans le ruleset GitHub sert de condition de fusion une fois la règle activée. [Workflow CI](../.github/workflows/ci.yml) · [Règle GitHub](../.github/rulesets/dev.json)
- **Livraison `dev` → `main`** · Après fusion sur GitHub, construire et publier une image par composant si ses entrées de build ont changé. Réutiliser les images publiées pour les entrées identiques et transmettre au VPS les digests OCI. Terraform déclenche l’application de la livraison via SSH sur le VPS. Compose réutilise les conteneurs dont l’image et la configuration sont identiques. Chaque nouveau service est déclaré avec ses entrées de build et son image de production. [Workflow de livraison](../.github/workflows/deploy.yml) · [Manifeste des images](../infra/service-images.json) · [Module Terraform](../infra/terraform/main.tf)

## Validation de la cible

Les services émettent des logs structurés reliés par `X-Correlation-Id` et propagent `traceparent`. Prometheus collecte les métriques Actuator et les indicateurs de saga, d’outbox et de circuit breaker. Grafana présente les tableaux de bord et Loki centralise les logs.

La démonstration couvre le Duel de bout en bout, le Show avec refus ou expiration et libération de la réservation acquise, ainsi que la panne du prestataire suivie de la reprise ou de la compensation. Les tests vérifient aussi l’idempotence, les callbacks perdus ou répétés, les droits d’accès, la concurrence sur les créneaux et le remplacement d’un seul service lors d’une modification isolée. Les exercices k6 et les seuils de la section 6 du SAD servent de référence pour les mesures. [SAD, sections 4 et 6](https://drive.google.com/file/d/1QqvzIc0qrxEqIRW3aRUQvhejImoBgDzo/view)
