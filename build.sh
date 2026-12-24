#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

BURP_APP="${BURP_APP:-/Applications/Burp Suite.app}"
BURP_JAR="${BURP_JAR:-$BURP_APP/Contents/Resources/app/burpsuite.jar}"
# Compile with a JDK 17+; prefer JAVA_HOME, then Burp's bundled runtime.
if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]]; then
    JDK_BIN="$JAVA_HOME/bin"
else
    JDK_BIN="$BURP_APP/Contents/Resources/jre.bundle/Contents/Home/bin"
fi

rm -rf build && mkdir -p build/classes
"$JDK_BIN/javac" --release 17 -Xlint:all -Xlint:-serial -implicit:none -encoding UTF-8 \
    -cp "$BURP_JAR" -d build/classes $(find src -name '*.java')

# Build the jar with the JDK's zip-compatible format: plain `zip` works without a `jar` tool.
rm -f burpshot.jar
(cd build/classes && zip -qr ../../burpshot.jar .)
echo "built: $(pwd)/burpshot.jar"
