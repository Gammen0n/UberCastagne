# Service Order

Order calcule le prix, persiste les commandes dans la base `orders` et pilote le parcours Duel ou Show. Le contrat HTTP décrit les routes publiques et le callback interne. Les clients lisent leur chronologie via Traefik. Les ordres de travail sont réclamés avec un bail PostgreSQL et conservent leur clé d’idempotence lors d’un rejeu. [Contrat OpenAPI](../../openapi/order.yaml)

## Dépendances

Les routes de Catalogue et Venues sont décrites dans leur contrat de réservation. [Contrat des participants](../../openapi/order-participants.yaml)

| Participant | API utilisée |
| --- | --- |
| Catalogue | Devis par combattant et plage horaire, création d’une demande, lecture de son statut, libération. Une transaction inscrit les décisions et les expirations dans l’outbox. |
| Venues | Devis par créneau, création d’un hold, confirmation et libération. La création est sérialisée par créneau. |
| Payment | Préautorisation, capture, libération, remboursement et versements. La lecture du dernier événement par étape permet de réconcilier aussi un échec dont le callback a été perdu. |

Les migrations SQL pour Order et les participants sont appliquées par le service Compose `migrate`. Les changements s’ajoutent aux migrations existantes. Les montants sont en centimes. Par défaut, la simulation d’assurance ajoute 4 000 centimes et les frais valent 10 % du sous-total combattants, salle et arbitre, arrondis au centime. Configurer ces montants avec `ORDER_INSURANCE_CENTS` et `ORDER_FEE_BASIS_POINTS`. Une réservation confirmée moins de 48 h avant la prestation déclenche la capture dès que possible.

## Identité et démonstration

Renseigner `ZITADEL_ISSUER`, `ZITADEL_API_PROJECT_ID` et `ZITADEL_ORGANIZATION_ID` dans l’environnement des API. Le projet de l’API doit figurer dans l’audience du jeton et le claim de rôles doit comporter l’organisation configurée. Renseigner le même projet côté frontend dans `VITE_ZITADEL_API_PROJECT_ID`. Le client OIDC doit émettre des **jetons d’accès JWT** et le compte client doit porter le booléen `age_verified`. Les rôles client, arbitre et administrateur sont configurables via `ORDER_CLIENT_ROLE`, `ORDER_REFEREE_ROLE` et `ORDER_ADMIN_ROLE`. Les comptes des combattants et des arbitres sont reliés par leur `sub` dans `fighters.user_id` et `referees.user_id`.

Les communications entre participants utilisent encore le jeton interne HS256 existant, avec vérification du service appelant côté Order, Catalogue et Venues. Payment conserve son webhook HMAC. Le formulaire de réservation attend le jeton opaque d’un prestataire et le prestataire simulé accepte par exemple `tok_visa_4242`.

Le test Docker utilise un émetteur JWT local, une clé éphémère et les données de démonstration. [Expérience Order](../../tests/experiments/order/README.md)
