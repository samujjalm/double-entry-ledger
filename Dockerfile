# ── build ──
FROM gradle:9-jdk25 AS build
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY src src
RUN gradle installDist --no-daemon -q

# ── run ──
FROM eclipse-temurin:25-jre
RUN useradd --system --uid 10001 ledger
COPY --from=build /src/build/install/ledger-service /app
USER ledger
EXPOSE 8080
ENTRYPOINT ["/app/bin/ledger-service"]
