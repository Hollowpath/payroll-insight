# Local, synthetic-data container images only. Build context: the repository root (see docker-compose.containers.yml).
# Base images are pinned to an exact tag AND digest; see docs/containers.md for the recorded versions.

# ---- build: compile the Spring Boot jar (tests are not run here; CI runs them) ----
FROM eclipse-temurin:21.0.13_9-jdk-alpine-3.24@sha256:82801f9dcdcbad5a05082aba8c86d1da5b72ccb498e71318b1f91b5a477887b3 AS build
WORKDIR /build
COPY backend/mvnw backend/pom.xml ./
COPY backend/.mvn .mvn
RUN sh ./mvnw -B -q dependency:go-offline
COPY backend/src src
RUN sh ./mvnw -B -q -o -DskipTests package \
 && cp target/hrpayroll-backend-*.jar /build/app.jar

# ---- runtime: JRE only, non-root, no owner credentials ----
FROM eclipse-temurin:21.0.13_9-jre-alpine-3.24@sha256:ac05c3c42b7c2f1a52c9bd52f01041fa1958231b15ebeae7420429cbc5baf474 AS runtime
RUN addgroup -S -g 10001 app && adduser -S -u 10001 -G app -h /app -s /sbin/nologin app \
 && mkdir -p /app/data/documents /run/seed \
 && chown -R 10001:10001 /app/data /run/seed
WORKDIR /app
COPY --from=build --chown=10001:10001 /build/app.jar /app/app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

# ---- migrate: one-shot owner-credential step (provision the runtime role, then Flyway). Never run the app from here. ----
# psql comes from the pinned PostgreSQL image; the Flyway CLI and its pinned JRE are copied from pinned images
# (all Alpine 3.24 except the Flyway CLI jars, which are platform independent). Flyway 12.4.0 matches the Spring Boot BOM.
FROM flyway/flyway:12.4.0-alpine@sha256:b43c3d9b7227687682a9124451ac3dbc9b0003eca65290ad1dcda760345bc680 AS flyway-cli
FROM eclipse-temurin:21.0.13_9-jre-alpine-3.24@sha256:ac05c3c42b7c2f1a52c9bd52f01041fa1958231b15ebeae7420429cbc5baf474 AS jre

FROM postgres:16.15-alpine3.24@sha256:aa6cb33cf4c19c765cefcf48d96176258800870a9a1e930ad126200f9d825139 AS migrate
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
COPY --from=flyway-cli /flyway /flyway
COPY backend/src/main/resources/db/migration /migrations
COPY backend/src/main/resources/db/provisioning/runtime_role.sql /provisioning/runtime_role.sql
# The cleanup role's script ships in the image but is never run by the default entrypoint: hosted deployments run it as an explicit
# step, `--entrypoint sh <image> /usr/local/bin/provision-maintenance.sh` (docs/hosted-runbook.md, "Database setup order").
COPY backend/src/main/resources/db/provisioning/maintenance_role.sql /provisioning/maintenance_role.sql
COPY backend/docker/provision-role.sh backend/docker/provision-maintenance.sh backend/docker/migrate.sh /usr/local/bin/
ENV JAVA_HOME=/opt/java/openjdk PATH=/opt/java/openjdk/bin:/flyway:$PATH HOME=/tmp
USER postgres
ENTRYPOINT ["sh", "/usr/local/bin/migrate.sh"]
