# Build the SPA, then serve it with unprivileged Nginx, which also proxies /api and /ws to the API.
FROM docker.io/library/node:22-alpine AS build
WORKDIR /src
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build

FROM docker.io/nginxinc/nginx-unprivileged:1.29-alpine
LABEL org.opencontainers.image.source=https://github.com/DimMarr/poly-openstack
# Rendered to /etc/nginx/conf.d/default.conf at startup by the image's envsubst entrypoint.
COPY nginx.conf /etc/nginx/templates/default.conf.template
ENV POLYOPENSTACK_HTTPS_PORT=30443
COPY --from=build /src/dist /usr/share/nginx/html
EXPOSE 8080 8443
