#!/usr/bin/env bash
set -e

# FUTURE READY LAUNCHER
# In the future, when the CLI is packaged into a standalone JAR,
# simply replace the './mvnw' line below with:
# java --enable-native-access=ALL-UNNAMED -jar target/astra-cli.jar "$@"

SCRIPT_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"
cd "$SCRIPT_DIR"

case " ${MAVEN_OPTS:-} " in
    *" --enable-native-access=ALL-UNNAMED "*) ;;
    *) export MAVEN_OPTS="--enable-native-access=ALL-UNNAMED${MAVEN_OPTS:+ $MAVEN_OPTS}" ;;
esac

exec ./mvnw -q compile exec:java -Dexec.mainClass="com.shravan.jcode_intelligence.cli.AstraCli"
