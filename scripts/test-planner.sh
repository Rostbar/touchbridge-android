#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
javac --release 17 -d "$out" \
  app/src/main/java/de/touchbridge/app/GestureFramePlanner.java \
  app/src/main/java/de/touchbridge/app/GestureStateMachine.java \
  app/src/main/java/de/touchbridge/app/JoystickGeometry.java \
  tests/java/de/touchbridge/app/GestureFramePlannerTest.java \
  tests/java/de/touchbridge/app/GestureStateMachineTest.java
java -cp "$out" de.touchbridge.app.GestureFramePlannerTest
java -cp "$out" de.touchbridge.app.GestureStateMachineTest
