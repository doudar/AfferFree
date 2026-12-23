#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C
apk=${1:?Supply a service APK}
aapt="${ANDROID_HOME:?Missing ANDROID_HOME}/build-tools/36.0.0/aapt"
manifest=$("$aapt" dump xmltree "$apk" AndroidManifest.xml)

# The original Bike can hold a passive binding. Never register a stock component.
if grep -Eq '\.(AffernetService|I(Aurora|Caesar|Phoenix)(Interface|Callback))"' <<<"$manifest"; then
    echo 'Unexpected stock component or diagnostic action in the manifest' >&2
    exit 1
fi
if ! grep -Fq '"com.onepeloton.affernetservice"' <<<"$manifest" ||
   ! grep -Fq '"org.afferfree.MANAGES_AFFERNET"' <<<"$manifest"; then
    echo 'Missing passive binding package query or ownership metadata' >&2
    exit 1
fi
if ! grep -Fq '"org.afferfree.client.USB"' <<<"$manifest"; then
    echo 'Missing USB-only binding action' >&2
    exit 1
fi
if ! grep -Fq '"org.afferfree.client.EQUIPMENT"' <<<"$manifest" ||
   ! grep -Fq '"com.peloton.service.SensorData"' <<<"$manifest"; then
    echo 'Missing equipment binding action or SensorData package query' >&2
    exit 1
fi

# DEX strings have a length prefix, sometimes a printable byte. Allow just
# the stock package, component, supported Binder descriptors and the two Android
# settings for controller family and variant. Both length bytes are nonprintable.
unexpected=$(unzip -p "$apk" 'classes*.dex' | tr -cs '[:print:]' '\n' |
    awk 'tolower($0) ~ /affernet|peloton_platform|stocklink/ &&
         $0 != "peloton_platform" && $0 != "peloton_platform_variant" &&
         !/^.?com\.onepeloton\.affernetservice(\.AffernetService|\.phoenix\.IPhoenix(Interface|Callback)|\.I(Bike|V1|Tread|Aurora|Caesar)(Interface|Callback))?$/')
if [[ -n "$unexpected" ]]; then
    printf 'Unexpected Affernet reference in service code\n%s\n' "$unexpected" >&2
    exit 1
fi
echo 'USB-only and equipment bindings verified. Stock references limited to the expected names.'

# The public release must never contain the debug log sink, even if its UI is closed.
actual=release
if unzip -p "$apk" 'classes*.dex' | grep -aF 'AfferFreeUsb' >/dev/null; then
    actual=debug
fi
expected=${2:-release}
if [[ $actual != "$expected" ]]; then
    echo "USB logging mismatch, expected $expected but found $actual" >&2
    exit 1
fi
echo "USB logging verified for $expected"
