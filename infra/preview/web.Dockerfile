# OPS-036: staff web app for one preview. Build context = frontend/ (FEF-012: pnpm workspace root; the app is apps/staff-web).
# The API URL is baked at build time (Next public env).
#   docker build -f infra/preview/web.Dockerfile --build-arg NEXT_PUBLIC_API_BASE_URL=https://<host>/v1 frontend
FROM node:22-alpine@sha256:4e5e4d771c83a7427bf92fa7706b43a3bb0e0374ff2583319a4af2e46e05e694 AS build
WORKDIR /app
RUN corepack enable
COPY package.json pnpm-lock.yaml pnpm-workspace.yaml ./
RUN pnpm fetch
COPY . .
RUN pnpm install --offline --frozen-lockfile
ARG NEXT_PUBLIC_API_BASE_URL
ENV NEXT_PUBLIC_API_BASE_URL=$NEXT_PUBLIC_API_BASE_URL NEXT_TELEMETRY_DISABLED=1
# CI=true: the prod re-install removes the dev node_modules, which pnpm refuses to do without a TTY unless it is told it runs in CI.
RUN pnpm --filter staff-web exec next build && CI=true pnpm install --offline --frozen-lockfile --prod

FROM node:22-alpine@sha256:4e5e4d771c83a7427bf92fa7706b43a3bb0e0374ff2583319a4af2e46e05e694
WORKDIR /app
COPY --from=build /app ./
# Runtime only runs `node`; drop the bundled npm/corepack, whose vendored deps (tar, cross-spawn, ...) trip the Trivy HIGH/CRITICAL gate.
RUN rm -rf /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/corepack /usr/local/bin/npm /usr/local/bin/npx /usr/local/bin/corepack
USER node
WORKDIR /app/apps/staff-web
EXPOSE 3000
CMD ["node_modules/.bin/next", "start", "-p", "3000"]
