# monster-proxy: your mycontact.monster contacts over CardDAV and LDAP from your own machine (README.md, "Docker").
# Built by build.sh from the program's jar. Phase 1 serves this computer only: run it with --network host (it listens
# on 127.0.0.1), or set MONSTER_PROXY_LISTEN=0.0.0.0 and publish the ports on 127.0.0.1 only. Company mode (an API key,
# mcm_…, e.g. MONSTER_API_KEY from the bridge image's env file) also serves the bridge's endpoints on 8080.
FROM eclipse-temurin:21-jre-alpine

LABEL org.opencontainers.image.title="monster-proxy" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.url="https://mycontact.monster" \
      org.opencontainers.image.description="Local proxy: your mycontact.monster contacts, opened on your machine, over CardDAV and LDAP"

RUN addgroup -S monster && adduser -S -G monster -h /data monster \
    && mkdir -p /data /opt/monster-proxy && chown monster:monster /data && chmod 700 /data
COPY monster-proxy.jar LICENSE /opt/monster-proxy/

USER monster
ENV MONSTER_STATE_DIR=/data MONSTER_PROXY_PORT=8380 MONSTER_PROXY_LDAP_PORT=3890
VOLUME ["/data"]
EXPOSE 8380 3890 8080
HEALTHCHECK --interval=60s --timeout=5s --start-period=20s \
    CMD wget -q -O /dev/null "http://127.0.0.1:${MONSTER_PROXY_PORT}/health" || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/opt/monster-proxy/monster-proxy.jar"]
CMD ["serve"]
