ARG BIG_AI_VERSION=0.6.120

FROM eclipse-temurin:25-jre-jammy

ARG BIG_AI_VERSION

# Outbound-only worker: it reads the chain DB and POSTs callbacks. It does not
# serve chain RPC, run consensus, or listen for peers.
RUN groupadd -g 10001 bigtai && useradd -u 10001 -g bigtai -m -s /bin/bash bigtai

WORKDIR /app
COPY --chown=bigtai:bigtai target/notify-worker-${BIG_AI_VERSION}.jar app.jar
RUN mkdir -p /app/logs && chown bigtai:bigtai /app/logs

USER bigtai

EXPOSE 8092

HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/${HEALTHCHECK_PORT:-${NOTIFY_PORT:-8092}}; printf 'GET /actuator/health HTTP/1.0\\r\\nHost: localhost\\r\\n\\r\\n' >&3; RESP=$(cat <&3); case \"$RESP\" in *\\\"status\\\":\\\"UP\\\"*) exit 0 ;; *) exit 1 ;; esac"]

# exec so java is pid 1 and docker stop reaches the JVM.
ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -XX:+ExitOnOutOfMemoryError -jar app.jar"]
