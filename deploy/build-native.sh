#!/usr/bin/env bash
# Build the backend as a GraalVM native executable (bwrap executor) inside a container.
# Output: backend/target/engine
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
IMAGE="${GRAALVM_IMAGE:-ghcr.io/graalvm/native-image-community:25}"
mkdir -p "$HOME/.m2"

AOT_PROPS="-Dexecutor.backend=bwrap -Dredis.enabled=true \
-Dspring.security.oauth2.client.registration.google.client-id=build \
-Dspring.security.oauth2.client.registration.google.client-secret=build"

docker run --rm \
  --user "$(id -u):$(id -g)" \
  -e HOME=/home/build -e MAVEN_CONFIG=/home/build/.m2 \
  -v "$HOME/.m2:/home/build/.m2" \
  -v "$ROOT/backend:/src" -w /src \
  --entrypoint sh "$IMAGE" -c \
  "sh mvnw -B -q -DskipTests -Pnative \"-Dspring-boot.aot.jvmArguments=$AOT_PROPS\" native:compile"

ls -lh "$ROOT/backend/target/engine"
