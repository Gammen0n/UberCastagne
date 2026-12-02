# UberCastagne

## Démarrage

Lancer l'ensemble du projet en mode développement :

```bash
cp .env.example .env   # une seule fois, puis changer les mots de passe
docker compose up --build
```

- La passerelle Traefik sert React sur http://localhost:5173 et le backend sur http://localhost:5173/api/health.
- Le catalogue et les salles sont accessibles sous `/api/v1/fighters` et `/api/v1/venues`. Les URLs `/api/fighters` et `/api/venues` restent disponibles pour le frontend actuel.
- Service de paiement (API interne, machine locale uniquement) : http://127.0.0.1:8084 ; prestataire de paiement simulé : http://127.0.0.1:8090

Les microservices écrits à part du back vivent dans `services/` : `services/payment` (Java, Spring Boot) et `services/mock-provider` (prestataire simulé). Le service de paiement et le prestataire simulé reçoivent leurs secrets (`PAYMENT_DB_PASSWORD`, `SERVICE_JWT_SECRET`, `PROVIDER_WEBHOOK_SECRET`) sous forme de fichiers Docker, pas de variables d'environnement : voir [services/payment/README.md](services/payment/README.md).

Les dossiers `front` et `back` sont montés comme volumes Docker : les changements locaux sont pris en compte sans reconstruire les images.

Pour exécuter les applications sans Docker, installer les dépendances dans chaque dossier puis lancer `npm run dev`.

## Authentification Zitadel

Créez une instance Zitadel, puis un projet et une application OIDC de type **User Agent**, avec le flux Authorization Code et PKCE. Configurez l'URI de redirection `http://localhost:5173/callback` et l'URI de retour après déconnexion `http://localhost:5173`. Utilisez exactement la même origine dans le navigateur et dans Zitadel (par exemple `localhost`, pas `127.0.0.1`). Activez le mode développement pour les URI HTTP locales si nécessaire.

Copiez `front/.env.example` vers `front/.env` et renseignez l'URL de votre instance et le client ID public. Aucun secret client ne doit être placé dans le frontend. Redémarrez le serveur après modification du fichier. Après connexion, l'application redirige vers `/fighters` ; la protection de cette route est côté navigateur. Toute API privée devra aussi vérifier les jetons côté serveur.

## Base de données

Un serveur PostgreSQL héberge une base par service (`orders`, `catalogue`, `venues`, `payment`). Chaque base a son propre rôle (`<base>_svc`), qui n'a pas accès aux autres bases (ADR-04).

- `db/init/00-init.sh` crée les rôles, les bases et les extensions, au tout premier démarrage (volume vide).
- `db/migrations/<base>/` contient le schéma, en fichiers numérotés (`001_initial.sql`, `002_…`).
- `db/seeds/<base>/` contient les données de démonstration.
- Le service `migrate` applique ce qui manque à **chaque** `docker compose up`, avant le back. Il note ce qui est fait dans la table `schema_migrations` de chaque base.
- Exception : la base `payment` n'est pas gérée par `migrate`. Le service de paiement applique ses propres migrations au démarrage avec Flyway (`services/payment/src/main/resources/db/migration/V<n>__….sql`, historique dans `flyway_schema_history`), pour rester déployable seul. Même règle : ne jamais modifier une migration appliquée, en écrire une nouvelle.

### Modifier le schéma

1. Créer un **nouveau** fichier dans la bonne base, avec le numéro suivant : `db/migrations/catalogue/002_add_fighter_nickname.sql`.
2. Y écrire le changement (`ALTER TABLE …`, `CREATE INDEX …`). Le fichier s'exécute dans une transaction : s'il échoue, rien n'est appliqué et le back ne démarre pas.
3. Lancer `docker compose up -d` (ou `docker compose run --rm migrate`). Les données existantes sont conservées.

Ne jamais modifier une migration déjà appliquée : le service `migrate` s'arrête avec une erreur, car le changement n'atteindrait jamais les bases existantes. Écrire une nouvelle migration à la place.

Pour repartir de données de démonstration neuves : `docker compose down -v`, puis `docker compose up -d`. Pour démarrer sans données de démonstration, passer `DEMO_SEED` à `"false"` dans `compose.yaml`.

Connexion depuis la machine : `localhost:5432` (ou le port `POSTGRES_HOST_PORT` du `.env`), par exemple `psql -h localhost -U catalogue_svc catalogue`.

### Données de démonstration

Créneaux et disponibilités : vendredis et samedis des quatre semaines qui suivent l'initialisation.

| Base | Contenu |
|------|---------|
| `catalogue` | 8 combattants (6 approuvés, 1 en attente, 1 suspendu), leurs tarifs Duel/Show, leurs disponibilités 17 h – 23 h, 20 avis (la note est la moyenne des avis, tenue à jour par un trigger) |
| `venues` | 4 salles (Pau, Bayonne, Toulouse, Bordeaux), 2 créneaux de 2 h par soirée |
| `orders` | 5 arbitres (4 actifs, 1 inactif) ; aucune commande |
| `payment` | tables vides |

Les comptes utilisateurs (clients, combattants, gérants, arbitres, admin) vivent dans Zitadel. Les tables applicatives gardent l'e-mail du compte et une colonne `user_id` (claim `sub` de Zitadel) à remplir une fois les comptes créés. Les e-mails de démonstration sont en `@castagne.local`.

## CI et déploiement

Le build Docker du frontend lit la configuration OIDC publique dans `infra/frontend.production.env`. L’application Zitadel de production utilise le rappel `https://castagne.pourcieux-lab.fr/callback` et revient à `https://castagne.pourcieux-lab.fr` après déconnexion. Une modification de ces paramètres déclenche le packaging du frontend lors de la prochaine livraison.

Sur les pull requests vers `dev`, GitHub Actions valide Compose et Terraform, puis lance les tests de démarrage et les suites npm disponibles. Après la première exécution, un administrateur du dépôt peut importer `.github/rulesets/dev.json` sous **Settings → Rules → Rulesets**. Cette règle impose une pull request et le succès de **Build et tests Docker Compose** pour fusionner vers `dev`.

La fusion d’une pull request de `dev` vers `main` déploie son commit sur le VPS Debian existant. Dans l’environnement GitHub **production**, configurer les valeurs suivantes.

| Type | Nom | Valeur |
|---|---|---|
| Variable | `VPS_HOST` | Adresse IP du VPS joignable sur le port SSH 22 |
| Variable | `VPS_USER` | Compte SSH avec les droits root ou un accès à `sudo -n` |
| Secret | `VPS_SSH_PRIVATE_KEY` | Clé privée de déploiement sans phrase secrète, dont la clé publique est autorisée pour ce compte |
| Secret | `VPS_KNOWN_HOSTS` | Ligne `known_hosts` pour l’adresse IP, construite à partir de la clé hôte vérifiée par l’accès SSH existant |

Le premier déploiement installe Docker et Terraform sur Debian si nécessaire, puis génère les mots de passe PostgreSQL sur le VPS. Les déploiements suivants réutilisent le même volume de données et le même état Terraform. Traefik publie l’application sur le port 8080. Pour un accès via Caddy sur le même hôte, configurer `reverse_proxy 127.0.0.1:8080` et définir `PRODUCTION_HTTP_BIND=127.0.0.1` dans le fichier d’environnement persistant du VPS.

Traefik limite les appels API à 20 requêtes par seconde avec des pointes de 40 par IP et par routeur. Derrière Caddy, renseigner `TRAEFIK_TRUSTED_PROXY_IPS` avec l’adresse source exacte de Caddy telle que Traefik la voit, et configurer `header_up X-Real-IP {client_ip}` dans le bloc `reverse_proxy` de Caddy. Tant que ce réglage manque, les clients derrière Caddy partagent la limite de l’adresse du proxy.

### Images et déploiement par service

GitHub Actions publie dans GitHub Container Registry les images du [manifeste de production](infra/service-images.json), dont celle de Traefik qui contient la [configuration de routage](infra/traefik/routes.yaml). Chaque image est identifiée par les fichiers dont elle dépend. Si ces fichiers sont identiques, le workflow réutilise l’image publiée. Le VPS récupère les références OCI exactes et Docker Compose ne recrée que les conteneurs dont l’image ou la configuration a changé. Les migrations s’exécutent au premier déploiement et quand leur configuration, leur image ou le conteneur PostgreSQL change.

Le catalogue et les salles sont actuellement servis par le même backend Vite. Pour basculer une route versionnée vers son service Spring Boot, modifier sa destination et retirer la réécriture temporaire du chemin. Ajouter le Dockerfile et ses fichiers d’entrée à `infra/service-images.json`, puis déclarer le service dans Compose et son image dans la surcharge de production, par exemple `ORDER_IMAGE`. Toute bibliothèque commune copiée dans une image doit figurer dans les entrées de cette image. Payment et le prestataire simulé communiquent via le réseau `external`. L’API interne de Payment et son webhook restent hors du routage public.

### Terraform en local

`./scripts/terraform` télécharge la version définie dans `.terraform-version` au premier appel, vérifie la somme SHA-256 publiée par HashiCorp et réutilise ensuite le binaire dans `.tools/`. Le lanceur requiert Python 3. Depuis la racine du dépôt, on peut valider et prévisualiser le déploiement sans accéder au VPS.

```bash
./scripts/terraform version
./scripts/terraform -chdir=infra/terraform init -input=false
./scripts/terraform -chdir=infra/terraform validate
./scripts/terraform -chdir=infra/terraform plan -input=false \
  -var="release_dir=$PWD" -var="env_file=$PWD/.env.example" \
  -var="image_env_file=$PWD/.env.example"
```
