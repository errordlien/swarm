#!/usr/bin/env bash
# Builds the Matrix project's encryption library for this computer. Android gets
# it ready-made in the crypto-android package, whose Kotlin half Windows uses as
# well. The two halves have to be the same version, or they refuse to work together.
#
#   desktop/scripts/build-crypto.sh <folder>   # then set SWARM_CRYPTO_DIR to it
#
# Needs git and Rust, and on Windows the MSVC build tools.
set -euo pipefail

# These go together: the tag crypto-v<version> in matrix-org/matrix-rust-components-kotlin
# names the commit in its message.
version=26.12.17
commit=997dd25af8db25ae7464a55f9bef20052bfb8185

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
wanted=$(sed -nE 's/^matrixCrypto = "([^"]+)".*/\1/p' "$root/gradle/libs.versions.toml")
[ "$wanted" = "$version" ] || { echo "libs.versions.toml has matrixCrypto $wanted, but this script builds $version. Change version and commit here too." >&2; exit 1; }

mkdir -p "${1:?usage: build-crypto.sh <folder>}"
out=$(cd "$1" && pwd)
work=${SWARM_CRYPTO_WORK:-$root/desktop/build/matrix-rust-sdk}
mkdir -p "$work"
git -C "$work" init -q
# By its full hash, so it can only be that code.
git -C "$work" fetch -q --depth 1 https://github.com/matrix-org/matrix-rust-sdk "$commit"
git -C "$work" checkout -q --force FETCH_HEAD
(cd "$work" && cargo rustc --locked -p matrix-sdk-crypto-ffi --lib --release --crate-type cdylib)

case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) lib=matrix_sdk_crypto_ffi.dll ;;
    Darwin) lib=libmatrix_sdk_crypto_ffi.dylib ;;
    *) lib=libmatrix_sdk_crypto_ffi.so ;;
esac
cp "$work/target/release/$lib" "$out/"
echo "Built $out/$lib"
