#!/bin/sh
# Builds the image locally (no push): sh docker/build.sh [tag]   (default monster-proxy:<version>)
# Works in the public repository (standalone build) and in the app repository (module :monster-proxy).
set -eu
MODULE=$(cd "$(dirname "$0")/.." && pwd)
VERSION=$(sed -n "s/^version = '\(.*\)'/\1/p" "$MODULE/build.gradle")
if [ -f "$MODULE/settings.gradle" ]; then
  (cd "$MODULE" && sh ./gradlew -q fatJar)
else
  (cd "$MODULE/.." && sh ./gradlew -q :monster-proxy:fatJar)
fi
JAR="$MODULE/build/libs/monster-proxy-$VERSION-all.jar"
TAG=${1:-monster-proxy:$VERSION}
CTX=$(mktemp -d)
trap 'rm -rf "$CTX"' EXIT
cp "$MODULE/docker/Dockerfile" "$MODULE/LICENSE" "$CTX/"
cp "$JAR" "$CTX/monster-proxy.jar"
docker build -q -t "$TAG" "$CTX"
echo "$TAG"
