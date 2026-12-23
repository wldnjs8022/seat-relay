# syntax=docker/dockerfile:1
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
COPY src/main src/main
# 내려받은 Gradle과 라이브러리는 이미지에 남기지 않고 다음 빌드에서 다시 쓴다.
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --console=plain bootJar

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/build/libs/seat-relay-*.jar app.jar
USER 1000
EXPOSE 8090
# exec 형식이라 java가 1번 프로세스다. docker kill -s KILL, STOP이 JVM에 바로 간다.
# 메모리가 바닥나면 스레드 몇 개만 죽은 채 남지 말고 아예 죽는다. 그래야 다른 서버가 이어받는다.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
