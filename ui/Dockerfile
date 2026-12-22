# The platform's own UI as a container on ECS (ADR 0023): nginx serves the React build, and
# /config.json is generated from environment variables when the container starts, so one image
# works in every environment. Non-root, and the root filesystem can be read-only: nginx writes
# only to /tmp and to /etc/nginx/conf.d (where the template is rendered).
FROM node:22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY index.html tsconfig.json vite.config.ts ./
COPY src ./src
RUN npm run build

FROM nginxinc/nginx-unprivileged:1.28-alpine
COPY nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /app/dist /usr/share/nginx/html
# Rendered by the image's entrypoint (envsubst on /etc/nginx/templates); only these are replaced,
# so nginx's own $uri and friends are left alone.
ENV NGINX_ENVSUBST_FILTER="^(COGNITO_DOMAIN|COGNITO_CLIENT_ID|GRAFANA_URL)$" \
    COGNITO_DOMAIN="" \
    COGNITO_CLIENT_ID="" \
    GRAFANA_URL=""
# On ECS both paths are task volumes. Fargate creates a volume owned by root (mode 0755) unless the
# image declares the path a VOLUME, in which case it takes the image's ownership: conf.d belongs to
# nginx here and /tmp is writable by everyone, so the non-root nginx can write both.
VOLUME ["/tmp", "/etc/nginx/conf.d"]
EXPOSE 8080
