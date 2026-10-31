FROM eclipse-temurin:25-jre-jammy

# Outbound-only worker: it reads the chain DB and POSTs callbacks. It does not
# serve chain RPC, run consensus, or listen for peers.
RUN groupadd -g 10001 bigtangle && useradd -u 10001 -g bigtangle -m -s /bin/bash bigtangle

WORKDIR /app
COPY --chown=bigtangle:bigtangle target/notify-worker-0.6.114.jar app.jar
RUN mkdir -p /app/logs && chown bigtangle:bigtangle /app/logs

USER bigtangle

EXPOSE 8092

HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/${HEALTHCHECK_PORT:-${NOTIFY_PORT:-8092}}; printf 'GET /actuator/health HTTP/1.0\\r\\nHost: localhost\\r\\n\\r\\n' >&3; RESP=$(cat <&3); case \"$RESP\" in *\\\"status\\\":\\\"UP\\\"*) exit 0 ;; *) exit 1 ;; esac"]

# exec so java is pid 1 and docker stop reaches the JVM.
ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -XX:+ExitOnOutOfMemoryError -jar app.jar"]
