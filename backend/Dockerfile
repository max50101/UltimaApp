FROM eclipse-temurin:21-jdk AS build
WORKDIR /source
COPY . .
RUN --mount=type=cache,target=/root/.gradle ./gradlew -PbackendOnly=true :server:installDist --no-daemon --max-workers=2 -Dorg.gradle.jvmargs=-Xmx1g
FROM eclipse-temurin:21-jre
RUN groupadd --system ultima && useradd --system --gid ultima ultima
WORKDIR /opt/ultima
COPY --from=build --chown=ultima:ultima /source/backend/build/install/server/ ./
COPY --from=build --chown=ultima:ultima /source/backend/scripts/lan-certificate.sh bin/lan-certificate
RUN install -d -o ultima -g ultima -m 700 /var/lib/ultima/blobs /run/ultima/tls
USER ultima
ENV ULTIMA_HOST=0.0.0.0
ENV ULTIMA_BLOB_DIRECTORY=/var/lib/ultima/blobs
EXPOSE 8080 8443
ENTRYPOINT ["bin/server"]
