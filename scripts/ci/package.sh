#!/usr/bin/env bash
set -euo pipefail

# Local builds default to previews. Never infer release intent from the presence of secrets.
channel=${1-build}
case "$channel" in
    build)
        if [[ -n ${AFFERFREE_KEYSTORE_BASE64:-}${AFFERFREE_KEY_ALIAS:-}${AFFERFREE_STORE_PASSWORD:-}${AFFERFREE_KEY_PASSWORD:-} ]]; then
            echo 'Refusing release credentials for a preview build' >&2
            exit 1
        fi
        ;;
    release|prerelease)
        : "${AFFERFREE_KEYSTORE_BASE64:?Missing AFFERFREE_KEYSTORE_BASE64}"
        : "${AFFERFREE_KEY_ALIAS:?Missing AFFERFREE_KEY_ALIAS}"
        : "${AFFERFREE_STORE_PASSWORD:?Missing AFFERFREE_STORE_PASSWORD}"
        : "${AFFERFREE_CERT_SHA256:?Missing AFFERFREE_CERT_SHA256}"
        expected=${AFFERFREE_CERT_SHA256//:/}
        [[ $expected =~ ^[[:xdigit:]]{64}$ ]] || { echo 'Invalid AFFERFREE_CERT_SHA256' >&2; exit 1; }
        ;;
    *) echo 'Expected build, prerelease or release' >&2; exit 1 ;;
esac

# Assemble only the distributable files, never local captures, test packages or reference APKs.
version=$(sed -n 's/^afferfreeVersion=//p' gradle.properties | tr -d '\r')
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "Invalid project version" >&2; exit 1; }
base="AfferFree-$version"
out=${OUT_DIR:-build/release}
mkdir -p "$out"
if [[ -n $(ls -A "$out") ]]; then
    echo 'build/release must be empty before packaging' >&2
    exit 1
fi
umask 077
tmp=$(mktemp -d)
apk="$base.apk"
trap 'rm -f "$tmp/signing.p12" "$tmp/$apk"; rmdir "$tmp"' EXIT
signer="${ANDROID_HOME:?Missing ANDROID_HOME}/build-tools/36.0.0/apksigner"
[[ -x $signer ]] || signer="$signer.bat"
if [[ $channel != build ]]; then
    export AFFERFREE_KEY_PASSWORD="${AFFERFREE_KEY_PASSWORD:-$AFFERFREE_STORE_PASSWORD}"
    printf '%s' "$AFFERFREE_KEYSTORE_BASE64" | base64 -d > "$tmp/signing.p12"
    unset AFFERFREE_KEYSTORE_BASE64
else
    # A single-use test certificate never grants access to the project signing key.
    apk="$base-test-key.apk"
    AFFERFREE_STORE_PASSWORD=$(openssl rand -hex 32)
    export AFFERFREE_STORE_PASSWORD
    export AFFERFREE_KEY_PASSWORD="$AFFERFREE_STORE_PASSWORD"
    AFFERFREE_KEY_ALIAS=preview
    keytool -genkeypair -alias preview -keystore "$tmp/signing.p12" -storetype PKCS12 \
        -storepass:env AFFERFREE_STORE_PASSWORD -keyalg RSA -keysize 3072 -validity 3650 \
        -dname "CN=AfferFree test build" -noprompt
fi
"$signer" sign --ks "$tmp/signing.p12" --ks-key-alias "$AFFERFREE_KEY_ALIAS" \
    --ks-pass env:AFFERFREE_STORE_PASSWORD --key-pass env:AFFERFREE_KEY_PASSWORD \
    --v4-signing-enabled false --out "$tmp/$apk" app/build/outputs/apk/release/app-release-unsigned.apk
unset AFFERFREE_STORE_PASSWORD AFFERFREE_KEY_PASSWORD AFFERFREE_KEY_ALIAS
rm -f "$tmp/signing.p12"
verification=$("$signer" verify --verbose --print-certs "$tmp/$apk")
printf '%s\n' "$verification"
if [[ $channel != build ]]; then
    # Match exactly one signer certificate, not the public key or the APK file digest.
    cert=$(sed -nE 's/^Signer #[0-9]+ certificate SHA-256 digest: ([[:xdigit:]]+)\r?$/\1/p' <<< "$verification")
    if [[ ${cert,,} != "${expected,,}" ]]; then
        echo 'APK signing certificate does not match AFFERFREE_CERT_SHA256' >&2
        exit 1
    fi
    if [[ -n ${GITHUB_OUTPUT:-} ]]; then
        printf 'cert_sha256=%s\n' "$cert" >> "$GITHUB_OUTPUT"
    fi
fi
bash scripts/ci/verify-usb.sh "$tmp/$apk"
mv "$tmp/$apk" "$out/$apk"
cp client/build/outputs/aar/client-release.aar "$out/$base-client.aar"
cp cli/build/distributions/afferfree.zip "$out/$base-cli.zip"
cp build/distributions/AfferFree-source.zip "$out/$base-source.zip"
for file in "$out"/*.zip "$out"/*.aar; do
    unzip -tq "$file"
    entries=$(unzip -Z1 "$file")
    if grep -Eiq '(^|/)(apks|captures|local\.properties)(/|$)|\.(apk|p12|jks|keystore)$' <<<"$entries"; then
        echo "Unexpected private file in $file" >&2
        exit 1
    fi
done
(
    cd "$out"
    sha256sum ./*.apk ./*.aar ./*.zip > SHA256SUMS.txt
    sha256sum -c SHA256SUMS.txt
)
