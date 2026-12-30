#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 1 ]; then
  echo "Usage: $0 <jar-path> [version] [arch] [output-dir]" >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
JAR_PATH="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
VERSION="${2:-0.1.0}"
ARCH="${3:-x64}"
OUTPUT_DIR="${4:-$REPO_ROOT/dist}"

# jpackage --app-version 仅允许数字点分格式（如 0.1.0）
APP_VERSION="${VERSION#v}"
APP_VERSION="${APP_VERSION%%-*}"
if ! [[ "$APP_VERSION" =~ ^[0-9]+(\.[0-9]+){0,2}$ ]]; then
  APP_VERSION="0.1.0"
fi

WORK_DIR="$REPO_ROOT/target/standalone-work"
INPUT_DIR="$WORK_DIR/input"
RUNTIME_DIR="$WORK_DIR/runtime"
APP_IMAGE_DEST="$WORK_DIR/app-image"

rm -rf "$WORK_DIR"
mkdir -p "$INPUT_DIR" "$APP_IMAGE_DEST" "$OUTPUT_DIR"
cp "$JAR_PATH" "$INPUT_DIR/restfs.jar"

MODULES="java.base,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.sql.rowset,java.xml,jdk.charsets,jdk.crypto.ec,jdk.jfr,jdk.management,jdk.net,jdk.unsupported,jdk.zipfs"

echo "Running jlink..."
jlink \
  --add-modules "$MODULES" \
  --strip-debug \
  --no-man-pages \
  --no-header-files \
  --compress=zip-6 \
  --output "$RUNTIME_DIR"

echo "Running jpackage (--type app-image)..."
jpackage \
  --type app-image \
  --name restfs \
  --app-version "$APP_VERSION" \
  --vendor "RestFS" \
  --description "RestFS self-hosted file service" \
  --input "$INPUT_DIR" \
  --main-jar restfs.jar \
  --runtime-image "$RUNTIME_DIR" \
  --dest "$APP_IMAGE_DEST" \
  --java-options "-Drestfs.standalone=true" \
  --java-options '-Drestfs.home=$ROOTDIR' \
  --java-options "-Dfile.encoding=UTF-8" \
  --java-options "-Djava.awt.headless=true" \
  --java-options "-XX:MaxRAMPercentage=65" \
  --java-options "-XX:+ExitOnOutOfMemoryError"

BUNDLE_ROOT="$APP_IMAGE_DEST/restfs"
mkdir -p "$BUNDLE_ROOT/config" "$BUNDLE_ROOT/sql" "$BUNDLE_ROOT/service"
cp "$SCRIPT_DIR/restfs.env.example" "$BUNDLE_ROOT/config/restfs.env.example"
cp "$SCRIPT_DIR/README.txt" "$BUNDLE_ROOT/README.txt"
cp "$SCRIPT_DIR/restfs.service" "$BUNDLE_ROOT/service/restfs.service"
cp "$REPO_ROOT/deploy/sql/mysql.sql" "$BUNDLE_ROOT/sql/mysql.sql"
cp "$REPO_ROOT/LICENSE" "$BUNDLE_ROOT/LICENSE"

ARCHIVE_NAME="restfs-${VERSION}-linux-${ARCH}"
mv "$BUNDLE_ROOT" "$WORK_DIR/$ARCHIVE_NAME"

TAR_PATH="$OUTPUT_DIR/${ARCHIVE_NAME}.tar.gz"
rm -f "$TAR_PATH"
echo "Creating archive $TAR_PATH..."
tar -C "$WORK_DIR" -czf "$TAR_PATH" "$ARCHIVE_NAME"

echo "Done: $TAR_PATH"
