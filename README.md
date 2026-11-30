# UberCastagne

## Démarrage

Créer une seule fois un fichier `.env` à la racine (il n'est jamais commité) avec les variables suivantes :

| Variable | Contenu |
|----------|---------|
| `POSTGRES_PASSWORD` | Mot de passe du superutilisateur PostgreSQL |
| `ORDERS_DB_PASSWORD`, `CATALOGUE_DB_PASSWORD`, `VENUES_DB_PASSWORD`, `PAYMENT_DB_PASSWORD` | Mot de passe du rôle de chaque base |
| `SERVICE_JWT_SECRET` | Clé des jetons entre services, au moins 32 caractères |
| `PROVIDER_WEBHOOK_SECRET` | Clé de signature des webhooks du prestataire de paiement, au moins 32 caractères |
| `POSTGRES_HOST_PORT`, `PAYMENT_HOST_PORT`, `MOCK_PROVIDER_HOST_PORT` | Facultatif : ports locaux (par défaut 5432, 8084, 8090) |

Une valeur aléatoire s'obtient avec `openssl rand -hex 32`. Le service de paiement et le prestataire simulé reçoivent leurs secrets sous forme de fichiers (Docker secrets), pas de variables d'environnement : voir [services/payment/README.md](services/payment/README.md). Puis lancer l'ensemble du projet en mode développement :

```bash
docker compose up --build
```

- Frontend React : http://localhost:5173
- Backend Vite : http://localhost:3000/api/health

Les dossiers `front` et `back` sont montés comme volumes Docker : les changements locaux sont pris en compte sans reconstruire les images.

Pour exécuter les applications sans Docker, installer les dépendances dans chaque dossier puis lancer `npm run dev`.

## Base de données

Un serveur PostgreSQL héberge une base par service (`orders`, `catalogue`, `venues`, `payment`). Chaque base a son propre rôle (`<base>_svc`), qui n'a pas accès aux autres bases (ADR-04).

- `db/init/00-init.sh` crée les rôles et les bases, puis exécute les scripts de `db/sql/<base>/` dans l'ordre.
- `db/sql/<base>/01-schema.sql` contient les tables et `02-seed.sql` les données de démonstration.
- Exception : le service de paiement crée son schéma lui-même au démarrage avec Flyway, à partir de `services/payment/src/main/resources/db/migration/`. Une modification du schéma se fait par une nouvelle migration (`V2__...sql`), jamais en modifiant `V1__init.sql`.

Les scripts ne s'exécutent **qu'au premier démarrage**, quand le volume est vide. Pour repartir de zéro après une modification :

```bash
docker compose down -v
docker compose up --build
```

Connexion depuis la machine : `localhost:5432`, par exemple `psql -h localhost -U catalogue_svc catalogue`.

### Données de démonstration

Créneaux et disponibilités : vendredis et samedis des quatre semaines qui suivent l'initialisation.

| Base | Contenu |
|------|---------|
| `catalogue` | 8 combattants (6 approuvés, 1 en attente, 1 suspendu), leurs tarifs Duel/Show, leurs disponibilités 17 h – 23 h |
| `venues` | 4 salles (Pau, Bayonne, Toulouse, Bordeaux), 2 créneaux de 2 h par soirée |
| `orders` | 5 arbitres (4 actifs, 1 inactif) ; aucune commande |
| `payment` | tables vides |

Les comptes utilisateurs (clients, combattants, gérants, arbitres, admin) vivent dans Zitadel. Les tables applicatives gardent l'e-mail du compte et une colonne `user_id` (claim `sub` de Zitadel) à remplir une fois les comptes créés. Les e-mails de démonstration sont en `@castagne.local`.
