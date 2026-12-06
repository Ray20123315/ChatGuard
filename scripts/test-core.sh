#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT HUP INT TERM
javac --release 21 -encoding UTF-8 -d "$OUT" src/main/java/tw/chatguard/core/*.java src/test/java/tw/chatguard/core/*.java
java -cp "$OUT" tw.chatguard.core.CoreTest
