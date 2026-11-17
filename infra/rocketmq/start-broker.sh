#!/bin/sh
set -eu

# Publish the broker address on the Compose network used by our Java clients.
set -- $(hostname -i)
test "$#" -gt 0
config=$(mktemp)
cp /stayora/broker.conf "$config"
printf '\nbrokerIP1=%s\n' "$1" >> "$config"
exec sh mqbroker -c "$config"
