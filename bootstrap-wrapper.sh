#!/usr/bin/env sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
url="https://raw.githubusercontent.com/gradle/gradle/v9.9.4/gradle/wrapper/gradle-wrapper.jar"
expected="621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8"
destination="$root/gradle/wrapper/gradle-wrapper.jar"
temporary=$(mktemp "${destination}.tmp.XXXXXX")
trap 'rm -f "$temporary"' 0
trap 'exit 1' HUP INT TERM
curl --fail --location "$url" --output "$temporary"
echo "$expected  $temporary" | sha256sum --check --status
chmod 644 "$temporary"
mv -f "$temporary" "$destination"
echo "Installed verified Gradle 9.9.4 wrapper JAR."
