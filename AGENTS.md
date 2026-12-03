# UberCastagne

Projet d’étude en architecture microservices. Le chantier actuel couvre l’infrastructure, la CI/CD et le déploiement automatique sur un VPS avec Terraform. Pour une tâche d’infrastructure, limiter les changements à ce périmètre, sauf demande explicite sur le code applicatif.

Toute modification dans `AGENTS.md` ou `CLAUDE.md` doit être reportée dans l’autre fichier dans la même livraison.

## Architecture cible

Suivre [l’architecture cible d’UberCastagne](docs/architecture-cible.md) pour les choix d’implémentation et de déploiement. Le document précise les frontières des services, la propriété des données, les contrats et les scénarios de validation.

## Repères dans le dépôt

- `front/` contient le frontend React. `services/` contient Catalogue, Venues, Payment et le prestataire de paiement simulé.
- `compose.yaml` définit l’environnement de développement. `db/` contient l’initialisation et les scripts SQL. Une instance PostgreSQL héberge quatre bases avec des rôles distincts pour `orders`, `catalogue`, `venues` et `payment`.
- Vérifier la branche courante avant de s’appuyer sur un fichier ou sur une fonctionnalité, car `main` et `dev` peuvent différer.

## Branches et fusions

1. Ne jamais pousser directement sur `main`. Pour chaque fonctionnalité ou correctif, créer une branche à partir de `dev` à jour et pousser les commits sur cette branche.
2. Nommer la branche `feat/<id>/<nom-court>` pour une fonctionnalité ou `fix/<id>/<nom-court>` pour un correctif. Utiliser un nom descriptif en minuscules avec des tirets, par exemple `feat/tpb7s0/deploiement-vps`.
3. Depuis la racine du dépôt, utiliser le script commun `./scripts/generate-branch-id.sh` pour obtenir l’identifiant. Le script encode le timestamp Unix en secondes en base 36 et vérifie les branches locales ainsi que celles publiées sur `origin`. En cas de collision, il attend la seconde suivante. Utiliser l’identifiant affiché tel quel.
4. Une fois le travail terminé, ouvrir une pull request de la branche de travail vers `dev` et la fusionner dans `dev`.
5. Pour déployer l’application, ouvrir et fusionner une pull request de `dev` vers `main`.

## Infrastructure et validation

- Le workflow `.github/workflows/ci.yml` teste les pull requests vers `dev`. La règle GitHub `.github/rulesets/dev.json` exige une pull request et le contrôle réussi `Build et tests Docker Compose` avant la fusion. Activer cette règle dans les paramètres du dépôt après le premier passage du workflow.
- Le workflow `.github/workflows/deploy.yml` déploie le commit issu d’une pull request fusionnée de `dev` vers `main` dans le même dépôt. Il utilise l’environnement GitHub `production` et applique `infra/terraform/` sur le VPS Debian via SSH. L’état Terraform et le fichier d’environnement persistent sous `~/.local/share/ubercastagne/` sur le VPS.
- Déclarer les images de production dans `infra/service-images.json`. Inclure chaque fichier consommé par le build dans ses entrées, y compris les bibliothèques communes. Le VPS reçoit des références OCI par digest et réemploie les conteneurs dont l’image et la configuration sont identiques.
- Depuis la racine, valider Compose avec `docker compose --env-file .env.example config --quiet`. Pour une modification du démarrage, reproduire les contrôles du workflow dans un projet Compose isolé avec des volumes temporaires.
- Exécuter Terraform via `./scripts/terraform`, qui utilise la version de `.terraform-version`. Vérifier le format avec `fmt -check`, valider la configuration après initialisation et relire le plan avant application.
- Garder les identifiants du VPS, les clés privées et l’état Terraform hors de Git. Utiliser `.env.example` pour les valeurs de démonstration.
