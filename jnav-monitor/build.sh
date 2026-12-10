#!/usr/bin/env bash
# Builds JNav Monitor with nothing but a JDK 21 (no Maven/Gradle download needed).
#   ./build.sh            compile, run unit tests, build target/jnav-monitor.jar
#   ./build.sh --full     also run the end-to-end integration test (~30 s)
set -euo pipefail
cd "$(dirname "$0")"

rm -rf out target
mkdir -p out/classes out/test-classes target

echo "==> Compiling"
javac --release 21 -d out/classes $(find src/main/java -name '*.java')
cp -r src/main/resources/. out/classes/

echo "==> Compiling tests"
javac --release 21 -cp out/classes -d out/test-classes $(find src/test/java -name '*.java')

echo "==> Running tests"
if [[ "${1:-}" == "--full" ]]; then
  java -cp out/classes:out/test-classes com.jnav.AllTests --integration
else
  java -cp out/classes:out/test-classes com.jnav.AllTests
fi

echo "==> Packaging"
printf 'Main-Class: com.jnav.App\n' > out/manifest.txt
jar --create --file target/jnav-monitor.jar --manifest out/manifest.txt -C out/classes .
echo "Built target/jnav-monitor.jar"
echo "Run:  java -jar target/jnav-monitor.jar demo   then open http://localhost:8080"
