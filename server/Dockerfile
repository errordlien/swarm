# Swarm for Honeycomb. Build what goes in it first, from the repository's root:
#   desktop/scripts/build-crypto.sh server/build/crypto
#   ./gradlew -p desktop :server:installDist
#   docker build -t honeycomb-swarm server
FROM eclipse-temurin:21-jre
ARG COMMIT=unknown
LABEL org.opencontainers.image.source=https://github.com/errordlien/swarm \
      org.opencontainers.image.licenses=AGPL-3.0 \
      org.opencontainers.image.revision=$COMMIT
COPY build/install/swarm/lib /app/lib
# Built from source for this image. Without it, the assistant can't be verified in Matrix.
COPY build/crypto/libmatrix_sdk_crypto_ffi.so /app/native/
COPY docker-run.sh /docker-run.sh
COPY build/LICENSE /usr/share/doc/swarm/LICENSE
ENV UID=10095 GID=10095 SWARM_DATA=/data SWARM_PORT=8095
VOLUME /data
EXPOSE 8095
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/$SWARM_PORT && printf 'GET /health HTTP/1.0\\r\\n\\r\\n' >&3 && grep -q '200 OK' <&3"]
CMD ["/docker-run.sh"]
