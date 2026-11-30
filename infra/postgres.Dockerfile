FROM postgres:17.6-alpine
COPY db/init/ /docker-entrypoint-initdb.d/
