#!/bin/sh
# Builds every release file into dist/: the Fabric jars for 26.3 and 26.2, and the Sunrise mod,
# plus dist/release-notes.md, which says what each file works on.
set -e

# The Sunrise build this release's .smod is made for: its release tag, and the commit pinned in
# sunrise/kbmanhunt/sunrise-mod.toml ([native] sunrise). Change both together.
SUNRISE_TAG=dev-2026-11-26-ba1f24e
SUNRISE_MC=26.3

version=$(sed -n 's/^mod_version *= *//p' gradle.properties | tr -d '\r')
smod_version=$(sed -n 's/^version *= *"\(.*\)"/\1/p' sunrise/kbmanhunt/sunrise-mod.toml | tr -d '\r')
if [ "$version" != "$smod_version" ]; then
    echo "gradle.properties says $version but sunrise/kbmanhunt/sunrise-mod.toml says $smod_version." >&2
    exit 1
fi

rm -rf dist
mkdir -p dist

rm -f build/libs/*.jar
./gradlew build
cp build/libs/kb-manhunt-*+26.3.jar dist/
rm -f build/libs/*.jar
./gradlew build -Pminecraft_version=26.2 -Pfabric_api_version=0.161.0+26.2
cp build/libs/kb-manhunt-*+26.2.jar dist/

smod="kb-manhunt-$version+$SUNRISE_MC-sunrise-$SUNRISE_TAG.smod"
(
    cd sunrise/kbmanhunt
    # The build needs MinGW from the toolchain's own folder (see CLAUDE.md, Sunrise).
    PATH="$HOME/.sunrise/bin:$HOME/.rustup/toolchains/1.99.1-x86_64-pc-windows-gnu/mingw64/bin:$PATH" cargo sunrise-mod build
)
cp sunrise/kbmanhunt/target/sunrise-mod/kbmanhunt.smod "dist/$smod"

cat > dist/release-notes.md <<NOTES
| File | Works on |
| --- | --- |
| \`kb-manhunt-$version+26.3.jar\` | Minecraft Java 26.3, Fabric |
| \`kb-manhunt-$version+26.2.jar\` | Minecraft Java 26.2, Fabric |
| \`$smod\` | Minecraft $SUNRISE_MC, Sunrise \`$SUNRISE_TAG\` only |
NOTES

ls -l dist
