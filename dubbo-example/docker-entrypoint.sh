#!/bin/sh
set -e

case "${1:-provider}" in
  provider) jar=/app/provider.jar ;;
  consumer) jar=/app/consumer.jar ;;
  *)
    echo "usage: $0 {provider|consumer}" >&2
    exit 1
    ;;
esac

shift 2>/dev/null || true
exec java -Xmx512m -Xms256m -jar "$jar" "$@"
