#!/usr/bin/env bash
set -euo pipefail
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fetch() { curl --retry 3 -fsSL "$1" -o "$2"; }
if ! javac -version 2>&1 | grep -q '^javac 21\.'; then
  url=https://corretto.aws/downloads/latest/amazon-corretto-21-x64-linux-jdk.tar.gz
  fetch "$url" "$tmp/java.tgz"
  fetch https://corretto.aws/downloads/latest_sha256/amazon-corretto-21-x64-linux-jdk.tar.gz "$tmp/java.sha"
  echo "$(cut -c1-64 "$tmp/java.sha")  $tmp/java.tgz" | sha256sum -c -
  mkdir "$tmp/jdk"
  tar xzf "$tmp/java.tgz" -C "$tmp/jdk" --strip-components 1
  export JAVA_HOME="$tmp/jdk" PATH="$tmp/jdk/bin:$PATH"
fi
if ! command -v mvn >/dev/null; then
  url=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.9/apache-maven-3.9.9-bin.tar.gz
  fetch "$url" "$tmp/maven.tgz"
  fetch "$url.sha512" "$tmp/mvn.sha"
  echo "$(cat "$tmp/mvn.sha")  $tmp/maven.tgz" | sha512sum -c -
  tar xzf "$tmp/maven.tgz" -C "$tmp"
  export PATH="$tmp/apache-maven-3.9.9/bin:$PATH"
fi
java -version
mvn -B -ntp verify
mkdir -p runtime public
if [ -d runtime/jre ]; then mv runtime/jre "$tmp/previous-jre"; fi
cp target/vse.jar runtime/
jlink --add-modules java.base,java.logging,java.management,java.sql,java.desktop,jdk.httpserver,jdk.unsupported,java.net.http --strip-debug --no-header-files --no-man-pages --output "$tmp/jre"
cp -R "$tmp/jre" runtime/
du -sh runtime
cp -r src/main/resources/ui/. public/
javac -cp runtime/vse.jar -d runtime deploy/DemoMain.java
node deploy/console.mjs
node --check public/app.js
node deploy/smoke.mjs
