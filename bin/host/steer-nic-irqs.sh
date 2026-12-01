#!/bin/sh
# Pin NIC IRQs (sfc0/sfc1, eno1 on duras, enp0s25 on scorilo) to housekeeping cores 0-1, off isolated cores 2-7.
# Installed as /usr/local/sbin/steer-nic-irqs.sh and run at boot by steer-nic-irqs.service.
n=0
for irq in $(grep -E 'sfc[01]|eno1|enp0s25' /proc/interrupts | awk -F: '{print $1}' | tr -d ' '); do
    if echo 0-1 > /proc/irq/$irq/smp_affinity_list 2>/dev/null; then n=$((n+1));
    else echo "WARN: could not set affinity for irq $irq" >&2; fi
done
echo "steer-nic-irqs: set $n IRQ(s) to CPUs 0-1"
