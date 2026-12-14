#!/bin/sh
# The Gradle wrapper jar must be the one Gradle published for the version in gradle-wrapper.properties (its SHA-256
# from services.gradle.org). Run from the repository root; used by the release workflows instead of a third-party action.
set -eu
PROPS=gradle/wrapper/gradle-wrapper.properties
JAR=gradle/wrapper/gradle-wrapper.jar
V=$(sed -nE 's/^distributionUrl=.*gradle-([0-9][0-9.]*)-(bin|all)\.zip$/\1/p' "$PROPS")
[ -n "$V" ] || { echo "no Gradle version in $PROPS" >&2; exit 1; }
WANT=$(curl -fsSL --proto '=https' --tlsv1.2 "https://services.gradle.org/distributions/gradle-$V-wrapper.jar.sha256" | tr -d ' \r\n')
if command -v sha256sum >/dev/null 2>&1; then HAVE=$(sha256sum "$JAR" | cut -d' ' -f1); else HAVE=$(shasum -a 256 "$JAR" | cut -d' ' -f1); fi
case "$WANT" in *[!0-9a-f]*|'') echo "no valid checksum from services.gradle.org for Gradle $V" >&2; exit 1;; esac
[ ${#WANT} -eq 64 ] || { echo "no valid checksum from services.gradle.org for Gradle $V" >&2; exit 1; }
[ "$WANT" = "$HAVE" ] || { echo "$JAR is not the wrapper of Gradle $V (sha256 $HAVE, expected $WANT)" >&2; exit 1; }
echo "$JAR is the wrapper of Gradle $V"
