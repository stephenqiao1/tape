# The viewer, from a bundle this repository already built.
#
# Same reasoning as the engine image: `pnpm build` produces `dist/`, and copying it means the
# container serves the bytes that `pnpm test` and `pnpm lint` ran against. A node build stage here
# would resolve the dependency tree a second time inside Docker and let the two diverge.
#
# nginx rather than a dev server: `vite preview` is documented as not for production, and what this
# needs is a static file server with correct caching headers, which nginx is.

FROM nginx:1.27-alpine

COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY dist/ /usr/share/nginx/html/

EXPOSE 80

HEALTHCHECK --interval=5s --timeout=3s --start-period=5s --retries=6 \
    CMD wget --quiet --spider http://localhost/ || exit 1
