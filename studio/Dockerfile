# HDSL Studio — API-only backend image.
#
# The UI lives in the panel SPA (HDSL-WEB/web/src/studio/), so this image has
# no frontend stage: it builds the jar and runs it. The panel normally launches
# the jar itself (brand instance); this image is for running the backend alone
# (debugging, or a panel that mounts it elsewhere).

# --- jar -------------------------------------------------------------------
FROM eclipse-temurin:21-jdk AS jar
WORKDIR /build
COPY . .
RUN ./gradlew jar --console=plain

# --- runtime ---------------------------------------------------------------
FROM eclipse-temurin:21-jre
COPY --from=jar /build/build/libs/studio.jar /app/studio.jar

EXPOSE 3080
VOLUME /data

ENTRYPOINT ["java", "-jar", "/app/studio.jar", "--data", "/data"]
CMD ["--port", "3080"]
