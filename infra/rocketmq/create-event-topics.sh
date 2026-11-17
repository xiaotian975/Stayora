#!/bin/sh
set -eu

for topic in StayoraEvents StayoraCloseDue; do
    java -Xms32m -Xmx96m -cp "../conf:../lib/*" \
        org.apache.rocketmq.tools.command.MQAdminStartup updateTopic \
        -n rocketmq-namesrv:9876 -b rocketmq-broker:10911 -t "$topic" -r 4 -w 4
done
