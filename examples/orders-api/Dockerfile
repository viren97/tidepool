# Build with Gradle inside Docker, run on a JRE. Tidepool's migrate step runs `java -jar app.jar --migrate-only` here too.
FROM gradle:jdk21 AS build
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts ./
RUN gradle --no-daemon -q dependencies > /dev/null
COPY src src
RUN gradle --no-daemon -q bootJar

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/build/libs/app.jar app.jar
COPY seed seed
EXPOSE 8080
USER 1000
ENTRYPOINT ["java", "-jar", "app.jar"]
