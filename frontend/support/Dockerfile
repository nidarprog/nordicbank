# syntax=docker/dockerfile:1.7
# The support app's web page: the React app built with npm and served by nginx. nginx passes the API calls and
# the login redirects on to the support backend, which is the portal backend run with PORTAL_STAFF=true. The
# browser only talks to one origin and the session cookie stays first party. The build context is frontend/support.

FROM node:26.15.0-alpine@sha256:86e5f875d14818ce8131f24a3e8936c20694140045b8f03b645e60534852424e AS build
WORKDIR /web
COPY package.json package-lock.json ./
# No install scripts: a package can't run code just by being installed.
RUN --mount=type=cache,target=/root/.npm npm ci --ignore-scripts --no-audit --no-fund
COPY . ./
RUN npm run build

FROM nginxinc/nginx-unprivileged:1.30.6-alpine@sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /web/dist /usr/share/nginx/html
EXPOSE 8443
