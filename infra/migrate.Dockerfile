FROM node:24-alpine
WORKDIR /app
COPY back/package*.json ./
RUN npm ci --omit=dev
COPY db/migrate.mjs ./db/
COPY db/migrations/ ./db/migrations/
COPY db/seeds/ ./db/seeds/
CMD ["node", "db/migrate.mjs"]
