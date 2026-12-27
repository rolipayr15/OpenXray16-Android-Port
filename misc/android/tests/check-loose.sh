#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/../../.."
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
base=android/app/src/main
c++ -std=c++17 -I"$base/cpp" misc/android/tests/loose-layout.cpp -o "$scratch/layout"
"$scratch/layout"
java -m jdk.compiler/com.sun.tools.javac.Main -d "$scratch" \
    "$base/java/org/openxray/android/LooseGameData.java" misc/android/tests/LooseGameDataTest.java misc/android/tests/DeferredGameDataTest.java
java -ea -cp "$scratch" org.openxray.android.LooseGameDataTest "$scratch/profile"
java -ea -cp "$scratch" org.openxray.android.DeferredGameDataTest "$scratch/deferred"
