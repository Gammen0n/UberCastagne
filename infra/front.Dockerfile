FROM node:24-alpine AS build
WORKDIR /app
COPY front/package*.json ./
RUN npm ci
COPY front/ ./
COPY infra/frontend.production.env ./.env.production
RUN npm run build

FROM nginx:alpine
COPY infra/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
