#!/bin/sh
# Creates or shows the self-signed LAN certificate kept in the TLS volume.
# Runs inside the backend image (it needs keytool); see backend/OPERATIONS.md.
set -eu
store=/run/ultima/tls/server.p12
: "${ULTIMA_TLS_PASSWORD:?Set ULTIMA_TLS_PASSWORD}"
case "${1:-}" in
  create)
    if [ -e "$store" ]; then
      echo "A certificate already exists and devices have pinned it. Nothing was changed." >&2
      exit 1
    fi
    : "${ULTIMA_TLS_NAMES:?Set ULTIMA_TLS_NAMES, for example ip:192.168.0.10,dns:ultima.lan}"
    umask 077
    keytool -genkeypair -alias ultima -keyalg EC -groupname secp256r1 -validity 3650 \
      -dname "CN=Ultima LAN server" -ext "SAN=$ULTIMA_TLS_NAMES" \
      -storetype PKCS12 -keystore "$store" -storepass:env ULTIMA_TLS_PASSWORD >/dev/null 2>&1
    ;;
  fingerprint) ;;
  *)
    echo "Usage: lan-certificate create|fingerprint" >&2
    exit 2
    ;;
esac
# Never prints key material: only the fingerprint devices pin, the names and the validity.
keytool -list -v -alias ultima -keystore "$store" -storepass:env ULTIMA_TLS_PASSWORD |
  grep -E "SHA256:|Valid from:|IPAddress:|DNSName:"
