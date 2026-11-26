FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace
COPY . .
ARG APP_MODULE
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon ":${APP_MODULE}:bootJar" && \
    cp "$(find "$(printf '%s' "${APP_MODULE}" | tr ':' '/')/build/libs" -name '*.jar' ! -name '*-plain.jar' -print -quit)" /application.jar

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S datatalk && adduser -S -G datatalk datatalk
WORKDIR /application
COPY --from=build --chown=datatalk:datatalk /application.jar ./application.jar
USER datatalk
ENTRYPOINT ["java", "-jar", "application.jar"]
