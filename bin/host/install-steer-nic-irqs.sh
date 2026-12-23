#!/bin/sh
# Installs and enables the NIC IRQ steering service (does not start it, so a running test is not disturbed).
# Works on duras (sfc0/sfc1 + eno1) and scorilo (sfc0/sfc1 + enp0s25).
# On scorilo it also retires the older sfc-only service (steer-sfc-irqs), which this one supersedes.
# Usage: sudo bin/host/install-steer-nic-irqs.sh
set -e
DIR="$(dirname "$(readlink -f "$0")")"
install -m 0755 "${DIR}/steer-nic-irqs.sh" /usr/local/sbin/steer-nic-irqs.sh
install -m 0644 "${DIR}/steer-nic-irqs.service" /etc/systemd/system/steer-nic-irqs.service
if systemctl list-unit-files steer-sfc-irqs.service 2> /dev/null | grep -q steer-sfc-irqs ; then
	systemctl disable steer-sfc-irqs.service
	echo "Disabled the old steer-sfc-irqs.service (still active until reboot; harmless, same cores)."
fi
systemctl daemon-reload
systemctl enable steer-nic-irqs.service
echo "Enabled. Takes effect at next boot; run 'sudo systemctl start steer-nic-irqs' to apply now."
