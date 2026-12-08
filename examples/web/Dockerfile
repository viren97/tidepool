# Static files on nginx; config.js is written from the env at container start (see 40-config.sh).
FROM nginx:1.29-alpine
COPY html /usr/share/nginx/html
COPY 40-config.sh /docker-entrypoint.d/40-config.sh
RUN chmod +x /docker-entrypoint.d/40-config.sh
EXPOSE 80
