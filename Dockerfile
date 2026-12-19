# LibraryManagement backend — console Java app (JPMS module) on MongoDB.
# Build context is this folder (repo root). Normally built via docker-compose.yml:
#   docker compose up --build
# or standalone:
#   docker build -t library-backend .
#   docker run -it -e MONGODB_URI=mongodb://host.docker.internal:27017 library-backend

# ---------- build stage ----------
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app

# MongoDB driver JARs (module-path for javac)
COPY LibraryManagement/lib ./lib
# Java sources (incl. module-info.java at src root)
COPY LibraryManagement/src ./src

RUN set -e; \
    mp=$(ls lib/*.jar | paste -sd ':'); \
    find src -name '*.java' > sources.txt; \
    mkdir -p bin; \
    javac --module-path "$mp" -d bin @sources.txt

# ---------- runtime stage ----------
FROM eclipse-temurin:21-jre
WORKDIR /app

COPY --from=build /app/bin ./bin
COPY --from=build /app/lib ./lib

# Runs the HTTP API server (api.ApiServer) on port 8080 — the React frontend
# reads/writes MongoDB exclusively through it. (The interactive console app,
# Main.Main, is run locally with the documented java command instead.)
# DB connection comes from environment variables (MONGODB_URI, MONGO_DB_NAME),
# which DbConfig prefers over the .env file — so no secrets go into the image.
EXPOSE 8080
CMD ["java", "--module-path", "bin:lib/bson-5.17.0.jar:lib/bson-record-codec-5.17.0.jar:lib/mongodb-driver-core-5.17.0.jar:lib/mongodb-driver-sync-5.17.0.jar:lib/slf4j-api-1.7.36.jar", "--module", "LibraryManagement/api.ApiServer"]
