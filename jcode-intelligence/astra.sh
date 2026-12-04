#!/usr/bin/env bash
set -e

# FUTURE READY LAUNCHER
# In the future, when the CLI is packaged into a standalone JAR,
# simply replace the './mvnw' line below with:
# java -jar target/astra-cli.jar "$@"

SCRIPT_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"
cd "$SCRIPT_DIR"

exec ./mvnw -q compile exec:java -Dexec.mainClass="com.shravan.jcode_intelligence.cli.AstraCli"
