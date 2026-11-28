#!/bin/sh
# Read only cgroup/process counters; never inspect process environments or credentials.
set -eu
for path in \
    /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.max \
    /sys/fs/cgroup/memory.peak /sys/fs/cgroup/memory.events \
    /sys/fs/cgroup/memory.swap.current /sys/fs/cgroup/memory.swap.max \
    /sys/fs/cgroup/memory.pressure /sys/fs/cgroup/memory.stat \
    /sys/fs/cgroup/cpu.stat /sys/fs/cgroup/cpu.pressure /sys/fs/cgroup/io.pressure \
    /sys/fs/cgroup/memory/memory.usage_in_bytes \
    /sys/fs/cgroup/memory/memory.limit_in_bytes \
    /sys/fs/cgroup/memory/memory.max_usage_in_bytes \
    /sys/fs/cgroup/memory/memory.failcnt \
    /sys/fs/cgroup/memory/memory.memsw.usage_in_bytes \
    /sys/fs/cgroup/memory/memory.stat
do
    if [ -r "$path" ]; then
        printf 'FILE %s\n' "$path"
        cat "$path"
    fi
done
printf 'FILE /proc/1/status\n'
while IFS= read -r line; do
    case "$line" in
        VmRSS:*|VmSwap:*|VmSize:*|Threads:*) printf '%s\n' "$line" ;;
    esac
done < /proc/1/status
