FROM eclipse-temurin:21-jdk AS terminal-build
WORKDIR /app
COPY settings.gradle build.gradle gradlew ./
COPY gradle/wrapper gradle/wrapper
RUN sed -i 's/\r$//' gradlew

COPY src/main src/main
RUN sh gradlew --no-daemon bootJar

FROM eclipse-temurin:21-jre AS terminal
WORKDIR /app
COPY --from=terminal-build /app/build/libs/*.jar application.jar
ENTRYPOINT ["java", "-jar", "application.jar"]
