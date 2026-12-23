#!/usr/bin/env bash
set -euo pipefail

# Exercise the real unsigned APK and apksigner without any project credentials.
unset AFFERFREE_KEYSTORE_BASE64 AFFERFREE_KEY_ALIAS AFFERFREE_STORE_PASSWORD AFFERFREE_KEY_PASSWORD AFFERFREE_CERT_SHA256
umask 077
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
export OUT_DIR="$tmp/rejected" GITHUB_OUTPUT="$tmp/output"
version=$(sed -n 's/^afferfreeVersion=//p' gradle.properties | tr -d '\r')
base="AfferFree-$version"

reject() {
    if bash scripts/ci/package.sh "$1" > "$tmp/log" 2>&1 || ! grep -Fq "$2" "$tmp/log" ||
        compgen -G "$OUT_DIR/*.apk" >/dev/null || [[ -s $GITHUB_OUTPUT ]]; then
        echo "Expected $1 packaging to stop with '$2' before producing a signed artifact" >&2
        cat "$tmp/log" >&2
        exit 1
    fi
}

reject '' 'Expected build, prerelease or release'
reject release 'Missing AFFERFREE_KEYSTORE_BASE64'
reject prerelease 'Missing AFFERFREE_KEYSTORE_BASE64'
OUT_DIR="$tmp/preview" bash scripts/ci/package.sh build
[[ -f "$tmp/preview/$base-test-key.apk" && ! -f "$tmp/preview/$base.apk" && ! -s $GITHUB_OUTPUT ]]

export AFFERFREE_KEY_ALIAS=fixture
AFFERFREE_STORE_PASSWORD=$(openssl rand -hex 32)
export AFFERFREE_STORE_PASSWORD
key_args=(-alias fixture -keystore "$tmp/fixture.p12" -storetype PKCS12 -storepass:env AFFERFREE_STORE_PASSWORD)
keytool -genkeypair "${key_args[@]}" -keyalg RSA -keysize 2048 -validity 2 -dname "CN=Signing test" -noprompt
AFFERFREE_KEYSTORE_BASE64=$(base64 < "$tmp/fixture.p12" | tr -d '\r\n')
export AFFERFREE_KEYSTORE_BASE64
reject build 'Refusing release credentials'
reject release 'Missing AFFERFREE_CERT_SHA256'
export AFFERFREE_CERT_SHA256=invalid
reject prerelease 'Invalid AFFERFREE_CERT_SHA256'
AFFERFREE_CERT_SHA256=$(printf '%064d' 0)
reject release 'APK signing certificate does not match'

# Compare against a digest computed independently from the DER certificate.
digest=$(keytool -exportcert "${key_args[@]}" | sha256sum | cut -d' ' -f1)
AFFERFREE_CERT_SHA256=$(sed 's/../&:/g; s/:$//' <<< "${digest^^}")
OUT_DIR="$tmp/signed" bash scripts/ci/package.sh release
[[ -f "$tmp/signed/$base.apk" && ! -f "$tmp/signed/$base-test-key.apk" ]]
grep -Fxq "cert_sha256=$digest" "$GITHUB_OUTPUT"
echo 'APK signing checks passed'
