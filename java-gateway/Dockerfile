ARG MAVEN_BASE_IMAGE=maven:3.9-eclipse-temurin-17
ARG JAVA_BASE_IMAGE=eclipse-temurin:17-jre-alpine
FROM ${MAVEN_BASE_IMAGE} AS build

WORKDIR /app
COPY .mvn .mvn
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 /bin/bash .mvn/retry-on-central-429.sh dependency:go-offline
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 /bin/bash .mvn/retry-on-central-429.sh package -DskipTests

FROM ${JAVA_BASE_IMAGE}

ARG ALPINE_MIRROR=https://dl-cdn.alpinelinux.org/alpine
RUN sed -i "s|https://dl-cdn.alpinelinux.org/alpine|${ALPINE_MIRROR}|g" /etc/apk/repositories \
    && apk upgrade --no-cache

WORKDIR /app
COPY --from=build /app/target/*.jar app.jar

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "app.jar"]
