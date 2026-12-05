#!/bin/sh
# Builds KB Manhunt for 26.3 and 26.2 into dist/.
set -e
mkdir -p dist
rm -f build/libs/*.jar
./gradlew build
cp build/libs/kb-manhunt-*+26.3.jar dist/
rm -f build/libs/*.jar
./gradlew build -Pminecraft_version=26.2 -Pfabric_api_version=0.161.0+26.2
cp build/libs/kb-manhunt-*+26.2.jar dist/
