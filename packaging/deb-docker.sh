#!/bin/sh
# Builds the .deb in a Debian-based container (jpackage makes a .deb only on a Debian-like system):
#   sh monster-proxy/packaging/deb-docker.sh      → monster-proxy/build/dist/monster-proxy_<version>_amd64.deb
# Needs Docker; uses host networking (as the other images here).
set -eu
MODULE=$(cd "$(dirname "$0")/.." && pwd)
if [ -f "$MODULE/settings.gradle" ]; then
  (cd "$MODULE" && sh ./gradlew -q fatJar)
else
  (cd "$MODULE/.." && sh ./gradlew -q :monster-proxy:fatJar)
fi
docker run --rm --network host -v "$MODULE:/m" -w /m eclipse-temurin:25-jdk sh -c '
  set -e
  apt-get update -qq >/dev/null && apt-get install -y -qq fakeroot binutils >/dev/null
  SKIP_BUILD=1 sh packaging/deb.sh
  chown -R '"$(id -u):$(id -g)"' build/dist'
