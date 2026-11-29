# Own relay (backend/relay) as a standard container: Fly.io today, any host tomorrow.
FROM denoland/deno:2.9.7
WORKDIR /app
COPY shared ./shared
# Profile layers (user files are gitignored but deployed from the local folder).
COPY profiles ./profiles
COPY relay ./relay
# Pre-fetch npm deps at build time so the first request doesn't download them.
RUN deno cache relay/main.ts && chown -R deno:deno /deno-dir
USER deno
ENV PORT=8080
EXPOSE 8080
# --cached-only: never resolve or download packages at start. 2026-11-28 a restart crashed the relay: deno
# re-resolved a newer transitive npm version (@babel/runtime) and could not write the root-owned cache.
CMD ["run", "--cached-only", "--allow-net", "--allow-env", "--allow-read", "relay/main.ts"]
