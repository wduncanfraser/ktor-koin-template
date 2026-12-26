# Image tags are written out in each FROM (not built from ARGs) so Dependabot can see and bump
# them. Keep the two gradle tags identical, and in step with gradle/wrapper/gradle-wrapper.properties.
ARG SERVICE_USER=template

# Stage 1: Cache Gradle dependencies
FROM gradle:9.9.4-jdk25-alpine AS cache
RUN mkdir -p /home/gradle/cache_home
ENV GRADLE_USER_HOME=/home/gradle/cache_home
COPY build.gradle.* gradle.properties gradle.lockfile /home/gradle/app/
COPY gradle /home/gradle/app/gradle
WORKDIR /home/gradle/app
RUN gradle clean build -i --stacktrace

# Stage 2: Build Application
FROM gradle:9.9.4-jdk25-alpine AS build
COPY --from=cache /home/gradle/cache_home /home/gradle/.gradle
COPY --chown=gradle:gradle . /home/gradle/src
WORKDIR /home/gradle/src
RUN gradle buildFatJar --no-daemon

# Stage 3: Create the Runtime Image
FROM eclipse-temurin:25.0.5.1_2-jre-alpine AS runtime
ARG SERVICE_USER
RUN addgroup --system ${SERVICE_USER} && \
  adduser --system --shell /bin/false -G ${SERVICE_USER} ${SERVICE_USER}
RUN mkdir /app
USER ${SERVICE_USER}
COPY --from=build /home/gradle/src/build/libs/*.jar /app/ktor-koin-template.jar
# Heap: 75% of the container's memory limit (the JVM's default is 25%), leaving the rest for metaspace, thread
# stacks and Netty's direct buffers. Exit on the first OutOfMemoryError so the container is restarted rather
# than left running broken. Parallel GC: below 1792 MB of memory the JVM would pick the single-threaded Serial
# collector, which spends more time paused; G1 costs more CPU per request at this size. Override by setting
# JAVA_TOOL_OPTIONS in the deployment.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -XX:+UseParallelGC"
# TODO: Track Netty changes to support Java 25 native access https://github.com/netty/netty/issues/15404
# -Dio.ktor.internal.disable.sfg=true: workaround for KTOR-6802 (Ktor SuspendFunctionGun leaks the
# coroutine ThreadLocal on Netty, breaking OpenTelemetry server-span tracing). Mirrors the app JVM
# arg in build.gradle.kts. Remove once KTOR-6802 is fixed upstream.
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-Dio.ktor.internal.disable.sfg=true", "-jar","/app/ktor-koin-template.jar"]
# 8080 serves the API; 9090 is the management port (health probes, metrics, log levels), never routed by an ingress.
EXPOSE 8080 9090
