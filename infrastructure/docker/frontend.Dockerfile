FROM node:22-alpine AS build
WORKDIR /workspace
COPY frontend/package.json frontend/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci
COPY frontend/ ./
RUN npm run build

FROM caddy:2-alpine
WORKDIR /srv
COPY infrastructure/caddy/Frontend.Caddyfile /etc/caddy/Caddyfile
COPY --from=build /workspace/dist/ /srv/
EXPOSE 8080
