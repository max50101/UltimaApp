#!/bin/sh
# Starts Ultima on macOS from the unpacked bundle. Needs Java 21 or newer.
cd "$(dirname "$0")" || exit 1
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/java}"
[ -x "$JAVA" ] || JAVA="$(/usr/libexec/java_home -v 21+ 2>/dev/null)/bin/java"
[ -x "$JAVA" ] || JAVA="$(command -v java)"
if [ ! -x "$JAVA" ]; then
  echo "Java 21 or newer is required. Install it, for example: brew install --cask temurin@21"
  exit 1
fi
exec "$JAVA" -Xdock:name=Ultima -cp "lib/*" app.ultima.desktop.MainKt
