# A minimal service to deploy on Mini-PaaS: nginx answering on port 8080 with the values of
# the revision's environment variables, plus a health check endpoint.
FROM nginx:1.31-alpine

# The nginx image renders /etc/nginx/templates/*.template with envsubst at startup.
COPY templates/default.conf.template /etc/nginx/templates/default.conf.template

ENV MESSAGE="Hello from Mini-PaaS" \
    APP_VERSION="1"

EXPOSE 8080
