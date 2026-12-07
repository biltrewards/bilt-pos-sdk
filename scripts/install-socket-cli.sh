#!/usr/bin/env bash
# Installs the pinned, checksum-verified Socket CLI into <install-dir> and prints
# the path to the `socket` executable on the last line.
#
# Usage: SOCKET="$(scripts/install-socket-cli.sh <install-dir>)"
# Runtime env: SOCKET_API_KEY is required by `socket scan`, not by this script.
set -euo pipefail

SOCKET_VERSION=1.18.1
# sha512 of https://registry.npmjs.org/socket/-/socket-<version>.tgz
SOCKET_SHA512=591ed298603808740e0d39a3bd3a8f1ec0a678741f6b2f3adcdc9c6cc363b36ceb4f96caf485e43a0991da120e14a6d575b37177e7186004bada510b3038a7d7

INSTALL_DIR=$(realpath "$1")
mkdir -p "$INSTALL_DIR"

curl -fsSL -o "$INSTALL_DIR/socket.tgz" \
  "https://registry.npmjs.org/socket/-/socket-${SOCKET_VERSION}.tgz"
echo "${SOCKET_SHA512}  $INSTALL_DIR/socket.tgz" | sha512sum -c - >&2

npm install --prefix "$INSTALL_DIR/cli" --ignore-scripts "$INSTALL_DIR/socket.tgz" >&2
echo "$INSTALL_DIR/cli/node_modules/.bin/socket"
