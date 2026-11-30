# UberCastagne

## Démarrage

Lancer l'ensemble du projet en mode développement :

```bash
docker compose up --build
```

- Frontend React : http://localhost:5173
- Backend Vite : http://localhost:3000/api/health

Les dossiers `front` et `back` sont montés comme volumes Docker : les changements locaux sont pris en compte sans reconstruire les images.

Pour exécuter les applications sans Docker, installer les dépendances dans chaque dossier puis lancer `npm run dev`.

## Authentification Zitadel

Créez une instance Zitadel, puis un projet et une application OIDC de type **User Agent**, avec le flux Authorization Code et PKCE. Configurez l'URI de redirection `http://localhost:5173/callback` et l'URI de retour après déconnexion `http://localhost:5173`. Utilisez exactement la même origine dans le navigateur et dans Zitadel (par exemple `localhost`, pas `127.0.0.1`). Activez le mode développement pour les URI HTTP locales si nécessaire.

Copiez `front/.env.example` vers `front/.env` et renseignez l'URL de votre instance et le client ID public. Aucun secret client ne doit être placé dans le frontend. Redémarrez le serveur après modification du fichier. Après connexion, l'application redirige vers `/fighters` ; cette route devra être protégée lors de son intégration. Toute API privée devra aussi vérifier les jetons côté serveur.
