# NexusDB node image: built once, run six times (two shards of three nodes).
#
# Build:  docker build -t nexusdb/node:0.1.0 .
# Run:    docker compose up -d      (see compose.yaml)

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY mvnw mvnw.cmd pom.xml ./
COPY .mvn .mvn
COPY nexus-common nexus-common
COPY nexus-storage nexus-storage
COPY nexus-raft nexus-raft
COPY nexus-rpc nexus-rpc
COPY nexus-server nexus-server
COPY nexus-client nexus-client
COPY nexus-benchmark nexus-benchmark
COPY integration-tests integration-tests
RUN ./mvnw -B -q -DskipTests package \
        -pl :nexus-server,:nexus-client -am && \
    ./mvnw -B -q dependency:copy-dependencies \
        -pl :nexus-server -Dmdep.outputDirectory=/deps

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/nexus-server/target/nexus-server-0.1.0-SNAPSHOT.jar /app/libs/server.jar
COPY --from=build /src/nexus-client/target/nexus-client-0.1.0-SNAPSHOT.jar /app/libs/client.jar
COPY --from=build /src/nexus-common/target/nexus-common-0.1.0-SNAPSHOT.jar /app/libs/
COPY --from=build /src/nexus-storage/target/nexus-storage-0.1.0-SNAPSHOT.jar /app/libs/
COPY --from=build /src/nexus-raft/target/nexus-raft-0.1.0-SNAPSHOT.jar /app/libs/
COPY --from=build /src/nexus-rpc/target/nexus-rpc-0.1.0-SNAPSHOT.jar /app/libs/
COPY --from=build /deps /app/deps
ENV JAVA_TOOL_OPTIONS="-XX:+UseSerialGC -Xmx512m"
EXPOSE 50051 39051
# Default command is overridden per-service in compose.yaml:
#   java -cp /app/libs/*:/app/deps/* io.nexusdb.server.ReplicatedServer ...
