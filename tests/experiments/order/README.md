# Vérifier le parcours Order avec Docker Compose

Depuis la racine du dépôt, sur un projet Compose dédié avec des volumes neufs.

```bash
export GATEWAY_HOST_PORT=55217 POSTGRES_HOST_PORT=55467 PAYMENT_HOST_PORT=55867 MOCK_PROVIDER_HOST_PORT=55967
compose=(docker compose --env-file .env.example -p uc-order-test -f compose.yaml -f tests/experiments/order/compose.test.yaml)
"${compose[@]}" up -d --build --wait
"${compose[@]}" exec -T postgres psql --username postgres --set ON_ERROR_STOP=1 < tests/experiments/order/fixtures.sql
"${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs
```

L’émetteur de test génère une clé RSA éphémère et fournit des jetons pour les comptes de démonstration. La surcharge de test est réservée au projet isolé. Elle valide les signatures, audiences et rôles sans dépendre de l’instance Zitadel. Les requêtes métier passent par Traefik, les trois participants et le prestataire simulé.

Pour vérifier la reprise et la fin du parcours sur la même stack, accélérer les échéances uniquement dans la base de test.

```bash
id=$("${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs prepare-recovery)
"${compose[@]}" restart order
"${compose[@]}" up -d --wait --no-build
"${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs verify-recovery "$id"
"${compose[@]}" exec -T postgres psql --username postgres --dbname orders --set ON_ERROR_STOP=1 \
  --command "UPDATE order_jobs SET due_at = now() WHERE order_id = '$id' AND action = 'CAPTURE'"
"${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs verify-capture "$id"
"${compose[@]}" exec -T postgres psql --username postgres --dbname orders --set ON_ERROR_STOP=1 \
  --command "UPDATE orders SET fight_at = now() - interval '1 minute' WHERE id = '$id'"
"${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs verify-result "$id"
```

Les scénarios de compensation suivants utilisent un Duel confirmé sur chaque créneau.

```bash
id=$("${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs prepare-confirmed)
"${compose[@]}" exec -T postgres psql --username postgres --dbname orders --set ON_ERROR_STOP=1   --command "UPDATE order_jobs SET due_at = now() WHERE order_id = '$id' AND action = 'CAPTURE'"
"${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs verify-capture "$id"
"${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs verify-refund "$id"
id=$("${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs prepare-confirmed)
"${compose[@]}" exec -T order-test-idp node /tests/smoke.mjs verify-withdrawal "$id"
```

Après les scénarios, supprimer la stack isolée avec `"${compose[@]}" down -v`.
