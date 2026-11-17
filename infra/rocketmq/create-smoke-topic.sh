#!/bin/sh
set -eu

# The bundled mqadmin launcher sets a 1 GiB heap. Run its entry point with a local heap.
exec java -Xms32m -Xmx96m -cp "../conf:../lib/*" \
    org.apache.rocketmq.tools.command.MQAdminStartup updateTopic \
    -n rocketmq-namesrv:9876 -b rocketmq-broker:10911 -t StayoraPhase0 -r 1 -w 1
