# ---- build stage: compile with the JDK only, run the unit tests, package the jar
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY build.sh ./
COPY src ./src
RUN chmod +x build.sh && ./build.sh

# ---- runtime stage: small JRE image, non-root user
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 1001 jnav
WORKDIR /app
COPY --from=build /src/target/jnav-monitor.jar app.jar
USER jnav
# 8080 dashboard · 8081 simulator API · 5017 rover NMEA/RTCM port · 2101 NTRIP caster
EXPOSE 8080 8081 5017 2101
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
CMD ["demo"]
