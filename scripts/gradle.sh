#!/usr/bin/env bash
# Runs the Gradle wrapper with the project-local toolchain when present.
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$ROOT"
exec ./gradlew "$@"
