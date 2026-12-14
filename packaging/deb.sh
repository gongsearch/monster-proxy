#!/bin/sh
# Builds an installer with jpackage (a bundled Java runtime); jpackage makes each kind only on its own system:
#   sh packaging/deb.sh            build/dist/monster-proxy_<v>_<arch>.deb   (Linux; needs dpkg-deb and fakeroot)
#   TYPE=rpm sh packaging/deb.sh   build/dist/monster-proxy-<v>-1.<arch>.rpm (Linux; needs rpmbuild)
#   TYPE=dmg sh packaging/deb.sh   build/dist/monster-proxy-<v>.dmg          (macOS; unsigned until there is an Apple account)
#   TYPE=msi sh packaging/deb.sh   build/dist/monster-proxy-<v>.msi          (Windows; needs the WiX Toolset; unsigned)
# The release workflow (.github/workflows/release.yml in the public repository) runs it on each system.
# Works in the public repository (standalone build) and in the app repository (module :monster-proxy).
set -eu
MODULE=$(cd "$(dirname "$0")/.." && pwd)
VERSION=$(sed -n "s/^version = '\(.*\)'/\1/p" "$MODULE/build.gradle")
TYPE=${TYPE:-deb}
if [ -z "${SKIP_BUILD:-}" ]; then
  if [ -f "$MODULE/settings.gradle" ]; then
    (cd "$MODULE" && sh ./gradlew -q fatJar)
  else
    (cd "$MODULE/.." && sh ./gradlew -q :monster-proxy:fatJar)
  fi
fi
command -v jpackage >/dev/null || { echo "jpackage (JDK 17+) is needed" >&2; exit 2; }
if [ "$TYPE" = deb ]; then command -v dpkg-deb >/dev/null || { echo "dpkg-deb is needed for a .deb (Debian/Ubuntu: it is there; elsewhere install dpkg)" >&2; exit 2; }; fi
IN=$(mktemp -d)
trap 'rm -rf "$IN"' EXIT
cp "$MODULE/build/libs/monster-proxy-$VERSION-all.jar" "$IN/monster-proxy.jar"
cp "$MODULE/LICENSE" "$IN/LICENSE"
mkdir -p "$MODULE/build/dist"
APP_VERSION=$VERSION
case "$TYPE" in
  deb|rpm) PLATFORM="--linux-package-name monster-proxy --linux-app-category net --linux-menu-group Network --install-dir /opt" ;;
  # macOS refuses a version starting with 0 (CFBundleVersion): 0.x.y is packaged as 1.x.y until the first 1.0
  dmg|pkg) APP_VERSION=$(echo "$VERSION" | sed 's/^0\./1./'); PLATFORM="--mac-package-identifier monster.mycontact.proxy --mac-package-name monster-proxy" ;;
  # a console program (it prints its addresses); a menu entry, upgrades in place (the fixed upgrade UUID)
  msi|exe) PLATFORM="--win-console --win-menu --win-menu-group monster-proxy --win-dir-chooser --win-upgrade-uuid 6f1c3b0e-7d5a-4f43-9a51-2a8f0c6d9e41" ;;
  *) echo "unknown TYPE $TYPE" >&2; exit 2 ;;
esac
# shellcheck disable=SC2086
jpackage --type "$TYPE" --name monster-proxy --app-version "$APP_VERSION" \
  --input "$IN" --main-jar monster-proxy.jar --main-class monster.mycontact.proxy.Main \
  --description "Local proxy: your mycontact.monster contacts over CardDAV and LDAP on this computer" \
  --vendor "mycontact.monster" --copyright "MIT License" --license-file "$IN/LICENSE" \
  $PLATFORM \
  --add-modules java.base,java.net.http,java.xml,java.logging,java.naming,java.security.sasl,java.management,jdk.httpserver,jdk.crypto.ec,jdk.unsupported,java.sql \
  --dest "$MODULE/build/dist"
ls -l "$MODULE/build/dist"
