# syntax=docker/dockerfile:1
#
# Stage 1 builds the UI with Node; stage 2 is plain nginx serving the static files. Node, npm and the
# sources never ship: the final image is nginx plus a few hundred KB of HTML, JS and CSS.
#
#   docker build -t zerosum-ui ui

FROM node:26-alpine AS build
WORKDIR /ui
# Dependencies first, so this layer is reused until package-lock.json changes. npm ci installs exactly
# what the lock file says.
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY . .
RUN npm run build

FROM nginx:stable-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /ui/dist /usr/share/nginx/html
EXPOSE 80
HEALTHCHECK --interval=10s --timeout=3s --retries=3 CMD wget -qO /dev/null http://127.0.0.1/ || exit 1
