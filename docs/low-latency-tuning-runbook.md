# Low-Latency Host Tuning Runbook

Reproducible steps to configure a Linux host for the trading system's busy-spin
threads: CPU isolation, tickless cores, RCU offload, IRQ steering, per-thread pinning,
and running Aeron over a Solarflare NIC (two-box setup). Reference host: **duras**
(8 cores, single socket). Second host: **scorilo** (32 cores, 2 sockets, Solarflare
X2522 — see the scorilo host-variant and Aeron-over-Solarflare sections).

Core principle learned on duras: **one dedicated, isolated core per busy-spin
thread.** Two non-yielding spin threads on one core, or a hot thread floating on a
shared/housekeeping core, both produce ~ms latency spikes. Keep ≥1–2 cores free for
the OS / GC / JIT (the "housekeeping" cores).

---

## Step 0 — Discovery (read-only; do this first on a new host)

The exact core ranges and IRQ steering depend on the host, so gather these before
changing anything:

```bash
lscpu                                              # cores, sockets, NUMA
nproc
grep -E 'CONFIG_NO_HZ_FULL|CONFIG_RCU_NOCB|CONFIG_HZ=' /boot/config-$(uname -r)
tuned-adm active                                   # current profile (parent to inherit)
cat /proc/cmdline                                  # existing isolcpus/nohz_full etc.
systemctl is-active irqbalance
ls -l /sys/class/net/                              # find the NIC interface(s)
```

For a NIC host also:
```bash
ethtool -i <iface>                                 # driver (sfc = Solarflare)
cat /sys/class/net/<iface>/device/numa_node        # NIC's NUMA node
grep -E 'CPU|<iface>|sfc' /proc/interrupts         # NIC IRQ → CPU mapping
```

Decide the core plan from this: which cores are housekeeping (OS/GC/JIT) and which
are isolated (one per hot thread), keeping hot threads and NIC IRQs on the NIC's
NUMA node if multi-socket.

**duras reference plan (8 cores, single socket):**

| Core | Role |
|---|---|
| 0, 1 | housekeeping (OS, GC, JIT, StatsReporter) |
| 2 | LH ExchangeClient PipeThread (TCP to exchange) |
| 3 | exchange SinkThread |
| 4 | serializer |
| 5 | LH TightLoopThread (bus + order processing) |
| 6 | market-maker TightLoopThread |
| 7 | Aeron media driver (`ThreadingMode=SHARED`, 1 thread) |

---

## Step 1 — CPU isolation via TuneD (single source of truth)

TuneD owns the kernel cmdline. Create a custom profile that inherits the current
latency profile (duras: `network-latency`, which supplies
`skew_tick=1 tsc=reliable rcupdate.rcu_normal_after_boot=1`) and adds the three
isolation params. Replace `2-7` with the host's isolated range.

```bash
sudo mkdir -p /etc/tuned/madrigal-lowlat && sudo tee /etc/tuned/madrigal-lowlat/tuned.conf >/dev/null <<'EOF'
[main]
summary=Madrigal low-latency: isolate the trading-system cores
include=network-latency

[variables]
isolated_cores=2-7

[bootloader]
cmdline_madrigal=isolcpus=${isolated_cores} nohz_full=${isolated_cores} rcu_nocbs=${isolated_cores}
EOF
```

If the host has hand-edited `isolcpus`/`nohz_full` in `/etc/default/grub`, back it up
and blank those `GRUB_CMDLINE_LINUX*` lines so TuneD is the only source:

```bash
sudo cp /etc/default/grub /etc/default/grub.bak
```

Apply and rebuild the bootloader, then reboot:

```bash
sudo tuned-adm profile madrigal-lowlat && sudo update-grub
sudo reboot
```

### Verify (after reboot)

```bash
cat /proc/cmdline                                  # each param once, no dups
cat /sys/devices/system/cpu/isolated               # -> isolated range
cat /sys/devices/system/cpu/nohz_full              # -> isolated range
tuned-adm active && tuned-adm verify
```

Tickless-under-load check (run while the app is running): busy isolated cores should
add ~0 over 10 s; housekeeping cores add ~10k/s at HZ=1000:

```bash
grep LOC /proc/interrupts; sleep 10; grep LOC /proc/interrupts
```

---

## Step 2 — Interrupts / IRQ steering

On duras the residual isolated-core ticks were block/device-mapper kworkers
(µs-level, left alone). On a NIC host this step is essential — keep NIC interrupts
off the hot cores.

Stop irqbalance so it can't move IRQs back:
```bash
sudo systemctl disable --now irqbalance
```

Steer device IRQs (NIC queues, NVMe/SATA, dm) to housekeeping cores. For each IRQ
number from `/proc/interrupts`:
```bash
echo 0-1 | sudo tee /proc/irq/<IRQ>/smp_affinity_list
```

The `echo` above is lost at reboot. On duras and scorilo, make it persistent with the systemd oneshot in
`bin/host/` (covers `sfc0`/`sfc1` and the stock NIC: `eno1` on duras, `enp0s25` on scorilo; on scorilo it also disables the older `steer-sfc-irqs` service; installs and enables without starting, so a
running test is not disturbed):
```bash
sudo bin/host/install-steer-nic-irqs.sh
sudo systemctl start steer-nic-irqs     # optional: apply now
```
Verify after a reboot, under traffic (queues only migrate on their next interrupt):
```bash
systemctl status steer-nic-irqs
for irq in $(grep -E 'sfc[01]|eno1|enp0s25' /proc/interrupts | awk -F: '{print $1}' | tr -d ' '); do
  echo "irq $irq affinity=$(cat /proc/irq/$irq/smp_affinity_list) effective=$(cat /proc/irq/$irq/effective_affinity_list)"
done
```
Without it, the boot-time default spreads NIC queues across all cores: in the Nov 28 boot the
`sfc1` TX-completion queue and all `eno1` interrupts landed on core 7 with the Aeron media
driver's spinner.

Restrict unbound/writeback workqueues to housekeeping (suppresses the dm/block
kworker ticks seen on duras); `3` = 0b11 = CPUs 0,1:
```bash
echo 3 | sudo tee /sys/devices/virtual/workqueue/cpumask /sys/bus/workqueue/devices/writeback/cpumask
```

Re-check the `LOC` delta and `/proc/interrupts` under load to confirm the isolated
cores are quiet.

### Solarflare NIC (scorilo)

- **Kernel TCP path:** steer the NIC RX/TX queue IRQs (`sfc-*` in `/proc/interrupts`)
  either onto the isolated core that busy-polls that socket (co-locate) or onto
  housekeeping — decide per design; keep them on the NIC's NUMA node.
- **Onload / ef_vi kernel-bypass:** the data path skips kernel IRQs entirely; still
  steer any residual NIC IRQs off the hot cores, and keep irqbalance off.
- For a **persistent** version of the steering (systemd oneshot), see the scorilo
  host-variant section below.

---

## Step 3 — App-level thread pinning

Not OS config — per-process knobs, one dedicated isolated core per busy-spin thread.

| Config | Sets | duras value |
|---|---|---|
| LH `pin.to.cpu` | ExchangeClient PipeThread (TCP) | 2 |
| LH `pin.tlt.to.cpu` | TightLoopThread (bus + order proc) | 5 |
| exchange `pin.to.cpu` | exchange SinkThread | 3 |
| serializer `pin.tlt.to.cpu` | serializer | 4 |
| market-maker `pin.tlt.to.cpu` | market-maker TightLoopThread | 6 |
| Aeron media driver | `threading.mode` + `pin.shared.to.cpu` etc. in `daemons-aeron/config/config-160.properties` (SHARED, 1 thread) | 7 |

Each process logs its placement at startup — confirm in the app log:
`Pinned to CPU N of {housekeeping set}`.

---

## Host variant: scorilo (NUMA, real Solarflare NIC)

scorilo differs from duras in three ways that change the plan. Status as of
2026-10-25: upgraded to Ubuntu 26.04 / kernel 7.0 — see "scorilo on Ubuntu 26.04"
below, which supersedes the 18.04-era notes in this section (kept for history).
App-level NUMA binding is still open.

**1. (Historical, 18.04 / kernel 4.15) Kernel couldn't do tickless/RCU-offload.**
That kernel had `# CONFIG_NO_HZ_FULL is not set` and no `CONFIG_RCU_NOCB`, so
`isolcpus` was the only isolation primitive and isolated busy cores kept the periodic
tick (HZ=250). **No longer applies:** the 7.0 kernel has `CONFIG_NO_HZ_FULL=y` and
`CONFIG_RCU_NOCB_CPU=y`, and scorilo now uses `nohz_full`/`rcu_nocbs` like duras.

**2. NUMA — the NIC is on node0.** 32 cores, 2 sockets: node0 = CPU 0–15 (holds both
`sfc` cards), node1 = CPU 16–31. All hot threads must live on **node0**, co-located
with the card; node1 is a QPI hop from the NIC and useless for this workload. Use
node0 cores 2–7 for the hot threads (mirrors duras's map exactly). The existing
`isolcpus=2-7,26-31` also isolates 26–31 on node1 — idle for the hot path, but
**deliberately kept** (reserved for tests); do not shorten the list.

**3. Real NIC → IRQ steering matters and must be made persistent.** But note the
baseline test is host-local loopback, so it does **not** traverse the card — the IRQ
steering only affects numbers once the setup goes over the wire (two machines) or
Onload TCP loopback accel is enabled.

### What was applied on scorilo (all persistent)

- `isolcpus=2-7,26-31` — already in the kernel cmdline (hand-set; left as-is rather
  than fighting the old TuneD's `[bootloader]` integration, which wasn't injecting
  `$tuned_params`).
- `sudo systemctl disable --now irqbalance` — persistent (survives reboot).
- **sfc IRQ steering via a systemd oneshot** (superseded 2026-12-01 by `bin/host/steer-nic-irqs`, which also covers the stock NIC `enp0s25`; same design) (chosen over a TuneD `[script]` — more
  deterministic ordering, independent of TuneD). Steers all `sfc0`/`sfc1` IRQs (34 counted on 2026-12-01 in the 7.0 kernel; not 64) to
  node0 housekeeping cores 0–1:

  `/usr/local/sbin/steer-sfc-irqs.sh`:
  ```sh
  #!/bin/sh
  # Pin Solarflare sfc IRQs to node0 housekeeping cores 0-1, off isolated hot cores 2-7.
  set -u
  n=0
  for irq in $(grep -E 'sfc[01]' /proc/interrupts | awk -F: '{print $1}' | tr -d ' '); do
      if echo 0-1 > /proc/irq/$irq/smp_affinity_list 2>/dev/null; then n=$((n+1));
      else echo "WARN: could not set affinity for irq $irq" >&2; fi
  done
  echo "steer-sfc-irqs: set $n sfc IRQ(s) to CPUs 0-1"
  ```
  `/etc/systemd/system/steer-sfc-irqs.service`:
  ```ini
  [Unit]
  Description=Pin Solarflare sfc IRQs to housekeeping cores 0-1
  After=sys-subsystem-net-devices-sfc0.device

  [Service]
  Type=oneshot
  RemainAfterExit=yes
  ExecStart=/usr/local/sbin/steer-sfc-irqs.sh

  [Install]
  WantedBy=multi-user.target
  ```
  `sudo chmod +x /usr/local/sbin/steer-sfc-irqs.sh && sudo systemctl daemon-reload && sudo systemctl enable --now steer-sfc-irqs.service`
- Thread pinning — same `config.properties` values as duras (all node0): `pin.to.cpu=2`
  (LH pipe), `pin.tlt.to.cpu=5` (LH TLT), exchange `pin.to.cpu=3`, serializer
  `pin.tlt.to.cpu=4`, market-maker `pin.tlt.to.cpu=6`, media driver SHARED on 7. (Since Dec 1 scorilo also
  isolates 8–9 and can run the driver DEDICATED: conductor 7, sender 8, receiver 9; see `config-170.properties`.)

### Verify on scorilo (post-reboot)

```bash
systemctl is-active steer-sfc-irqs.service; systemctl is-enabled steer-sfc-irqs.service
journalctl -b -u steer-sfc-irqs.service --no-pager        # "set 64 sfc IRQ(s)"
systemctl is-active irqbalance; cat /sys/devices/system/cpu/isolated
grep LOC /proc/interrupts; sleep 10; grep LOC /proc/interrupts   # while app is loaded
```

Reading the `LOC` delta on scorilo: hot cores **2–7 ≈ 250/s** (the HZ=250 tick — this
IS the no-`nohz_full` shortcoming; duras was ~0), isolated-idle **26–31 ≈ 0/s**
(tickless), housekeeping busy with hrtimers. A clean ~250/s on 2–7 with no more also
confirms each hot core runs a single pinned thread (no co-runner).

**IRQ-steering caveat (important):** `smp_affinity_list` will read `0-1`, but
`effective_affinity_list` only migrates a queue on its *next* interrupt. With the card
**uncabled/idle** (or on a loopback-only test) the queues never fire, so
`effective_affinity_list` still shows the boot-time spread across all cores — this is
expected, not a failure. Re-verify once there's a link + traffic: active queues should
then land on 0/1, off 2–7.

### Open items on scorilo

- **NUMA-bind the JVMs** to node0 (not yet done): launch each trading process under
  `numactl --cpunodebind=0 --membind=0 <java …>` so heaps + non-pinned threads stay on
  node0 with the hot threads and NIC. The LOC delta showed housekeeping busy on node1
  (16–25), i.e. the JVMs currently span both sockets → cross-QPI heap access. Launch
  flag only, no code change. Verify: node1 cores 16–25 go quiet afterward.
- **Verify sfc IRQ steering under traffic.** The link to duras is now up (25 Gb/s), so
  check that active `sfc1` queues land on CPUs 0/1 (`effective_affinity_list`) during
  a run (see caveat above). Onload bypass traffic fires few kernel IRQs, so test with
  kernel traffic too.
- **Investigate the Onload latency tail** (≥99.9% step to ~8–9 µs, 125 µs max in the
  sockperf baseline): compare `LOC`/`/proc/interrupts` deltas on the pinned cores of
  both scorilo and duras during a run to find which host and source (timer, IRQ, SMI).
- **Run the trading system over the sfc link** (exchange on one host, LH + market
  maker on the other, Aeron `interface=10.10.10.0/24`, under `onload`) and compare with
  the loopback baseline.
- **Clean up leftovers on duras** (harmless): the old `~/onload` source tree
  (commit `9f330e70`) and `/usr/src/onload-7.1.0.265*`.
- **Node1 isolation (`26-31`)** — intentionally kept for tests; not an open item.

---

## scorilo on Ubuntu 26.04 (kernel 7.0): upgrade, TuneD, TSC skew, Onload

Done 2026-10-25. scorilo went 18.04 → 20.04 → 22.04 → 24.04 → 26.04.1 with
`do-release-upgrade` (no direct 18→26 path; each LTS must be fully
`apt full-upgrade`d and rebooted before the next hop; 26.04 is offered once 26.04.1
is out, no `-d` needed). Answers used: restart services automatically = yes; keep the
local version of every modified config file (`sshd_config`, `/etc/default/grub`,
`/etc/tuned/bootcmdline`). Before the first hop, `onload-dkms` and `sfc-dkms` were
purged so DKMS wouldn't try to rebuild them for every intermediate kernel; the stock
kernel then drove the X2522 (`sfc0`/`sfc1`) from 20.04 on.

### TuneD profile (`/etc/tuned/profiles/madrigal-lowlat/tuned.conf`)

The profile is **self-contained** (not `include=network-latency`) because it must not
inherit `tsc=reliable` (see next section). `isolcpus=2-7,26-31` stays hand-set in
`/etc/default/grub` (which already carries `$tuned_params`); the profile adds the rest:

```ini
[main]
summary=Madrigal low-latency: network-latency settings minus tsc=reliable, tickless + RCU offload on the isolated cores
include=latency-performance

[variables]
isolated_cores=2-7,26-31

[vm]
transparent_hugepages=never

[sysctl]
net.core.busy_read=50
net.core.busy_poll=50
net.ipv4.tcp_fastopen=3
kernel.numa_balancing=0
kernel.hung_task_timeout_secs = 600
kernel.nmi_watchdog = 0
vm.stat_interval = 10
kernel.timer_migration = 0

[bootloader]
cmdline_madrigal=skew_tick=1 rcupdate.rcu_normal_after_boot=1 nohz_full=${isolated_cores} rcu_nocbs=${isolated_cores}

[rtentsk]
```

Apply with `sudo tuned-adm profile madrigal-lowlat` and reboot. Expected
`/proc/cmdline`: `isolcpus=2-7,26-31 skew_tick=1 rcupdate.rcu_normal_after_boot=1
nohz_full=2-7,26-31 rcu_nocbs=2-7,26-31`; `tuned-adm verify` passes. irqbalance is no
longer installed; `steer-sfc-irqs.service` survived the upgrade (now steers 50 IRQs).

### TSC skew between sockets — do NOT use `tsc=reliable` on scorilo

The BIOS leaves socket 1 (CPUs 16–31) ~6000–9000 s behind socket 0 on the TSC (value
differs on every cold boot; kernel logs `[Firmware Bug]: TSC ADJUST`). `tsc=reliable`
(set by the stock `network-latency` profile) makes the kernel skip the TSC sync test
that repairs this, so `CLOCK_MONOTONIC`/`System.nanoTime()` jump when a thread crosses
sockets, and Onload logged `WARNING: cpu_khz computed to be <garbage>`. Without
`tsc=reliable` the kernel logs `TSC ADJUST compensate: CPU16 observed … warp` at boot,
the clocksource stays `tsc`, and the offsets drop to a few µs. Check after any
kernel/BIOS/profile change with a per-CPU `rdtsc` pin test (read TSC on CPU0, CPU n,
CPU0 again; offset = b − (a+d)/2; all CPUs should be within a few thousand ticks).
Hot threads stay on node0 regardless, so this mostly protects anything that strays
onto node1 — another reason for the `numactl` node0 binding.

### Onload on kernel 7.0

Built from git master (`a9451255`, 9.2 line — the README's supported range is kernels
6.1–7.0 on the head of the tree; tags lag), as DEB packages with DKMS:

```bash
sudo apt install -y build-essential git dkms linux-headers-$(uname -r) libcap-dev \
  libpcap-dev libmnl-dev libnl-3-dev libnl-route-3-dev libssl-dev \
  debhelper dh-dkms devscripts fakeroot dpkg-dev dh-python python3-all pybuild-plugin-pyproject
git clone https://github.com/Xilinx-CNS/onload.git && cd onload
./scripts/onload_mkpackage          # rm leftover onload-*.tgz first if re-running
sudo apt install -y ./onload-dkms_*.deb ./onload-user_*.deb ./onload-dev_*.deb
sudo onload_tool reload             # first load without rebooting
```

The DKMS package builds Onload's own `sfc`, `sfc_char`, `sfc_resource` and `onload`
modules (replacing the in-kernel `sfc`) and rebuilds them on kernel updates. Modules
auto-load at boot. Verified: `onload_stackdump` lists a stack for a socket bound on an
`sfc1` address under `onload python3 …` (so the card's licence is accepted) and shows
`khz: 2095147`.

**duras uses the same build.** Its old manual `onload_install` (commit `9f330e70`) had
no modules for newer kernels (6.8.0-147) after a kernel update. It was replaced on
2026-10-25: `sudo onload_uninstall`, then the same three `.deb` files (copied from
scorilo with `scp`) installed with `apt`; DKMS now rebuilds the modules per kernel.
**duras upgraded to Ubuntu 26.04.1 (kernel 7.0.0-42) on 2026-10-30**, single hop from
24.04.5 (first fully updated 24.04.2 → 24.04.5), same prompt answers as scorilo. The
tuned profile (`/etc/tuned/madrigal-lowlat/`, old path, includes `network-latency` with
`tsc=reliable` — fine on single-socket duras) and the netplan config survived
unchanged; DKMS rebuilt Onload for 7.0 during the upgrade. On duras DKMS installed the
modules uncompressed into `/lib/modules/7.0.0-42-generic/extra/` (not `updates/dkms/*.zst`
as on scorilo) and `dkms status` says "Differences between built and installed
modules" — harmless: running and on-disk `srcversion` match and `dmesg` shows
`Onload 0~a945125`.

Back-to-back link: scorilo `sfc1` = `10.10.10.172/24`, duras `sfc1` = `10.10.10.162/24`
(persistent via duras's `/etc/netplan/99_config.yaml`), 25 Gb/s full duplex,
ping RTT ~15–50 µs. After `onload_tool reload` an interface can come back
administratively down on duras — `sudo ip link set sfc1 up`.

### Reference baseline: sockperf UDP ping-pong over the sfc link (kernel vs Onload)

Measured 2026-10-25 between scorilo (client) and duras (server), direct 25 Gb/s link
(`10.10.10.172` ↔ `10.10.10.162`), `madrigal-lowlat` profile on scorilo, Onload build
`0~a945125` on both ends. Both processes pinned to isolated core 2 (node0 on scorilo).
`sockperf` reports **one-way** latency (half the round trip); 64-byte messages, 20 s:

```bash
# server (duras)
[onload --profile=latency] taskset -c 2 sockperf server -i 10.10.10.162 -p 11111
# client (scorilo)
[onload --profile=latency] taskset -c 2 sockperf ping-pong -i 10.10.10.162 -p 11111 -m 64 -t 20
```

| One-way latency | Kernel | Onload (`--profile=latency`) |
|---|---|---|
| Average (std-dev) | 4.33 µs (0.50) | **1.11 µs** (0.28) |
| Median | 4.28 µs | 1.09 µs |
| Minimum | 4.06 µs | 1.02 µs |
| 99th percentile | 4.65 µs | 1.23 µs |
| 99.9th percentile | 12.0 µs | 8.3 µs |
| 99.99th percentile | 12.8 µs | 9.3 µs |
| Worst observation | 163 µs | 125 µs |
| Messages in 20 s | 2.3 M | 8.9 M |

**Re-run after duras moved to Ubuntu 26.04 / kernel 7.0.0-42** (both hosts now on
7.0, same Onload build, same commands, both sides showed the `Using Onload` banner):

| One-way latency, Onload | duras on 6.8 (above) | both on 7.0 |
|---|---|---|
| Average (std-dev) | 1.105 µs (0.28) | 1.106 µs (0.38) |
| Median | 1.091 µs | 1.077 µs |
| Minimum | 1.018 µs | 1.003 µs |
| 99th percentile | 1.227 µs | 1.268 µs |
| 99.9th percentile | 8.3 µs | 8.6 µs |
| 99.99th percentile | 9.3 µs | 10.6 µs |
| Worst observation | 125 µs | 19 µs |

No regression from the 6.8 → 7.0 move on duras. The 99.9% step to ~8–9 µs is still
there (so it is not a 6.8-only artifact); the lower worst case is probably just a
quieter 20 s sample, since single maxima are noisy.

Conclusions:
- Onload cuts the median from ~4.3 µs to ~1.1 µs (≈4×) and raises message rate by the
  same factor; 0 drops/duplicates/reordering in both runs. This confirms the full
  chain works: scorilo and duras Onload builds, card licence, tuning, cabling.
- The plain-kernel path is already good (4.3 µs) thanks to `busy_read`/`busy_poll`,
  the performance governor and isolated cores.
- The body of the Onload distribution is very tight (25th–99th percentile within
  1.075–1.23 µs). The tail is not: a regular step to ~8–9 µs at ≥99.9% and rare
  spikes (125 µs max). The kernel run shows a similar step (12 µs at 99.9%), so it is
  not caused by Onload. Not yet investigated; if it matters, compare `LOC` and
  `/proc/interrupts` deltas on the pinned cores of **both** hosts while the test runs
  to find which side (timer, IRQ, SMI) causes it.
- Always confirm the `oo:<app>[pid]: Using Onload …` banner appears on both sides —
  without it the run is not accelerated and the numbers mean nothing.

Harmless dmesg noise: `pcie_tph_get_cpu_st error(-22)`; `ethtool`
prints `netlink error: Operation not permitted` without sudo.

---

## Aeron over the Solarflare card (two-box setup)

By default the internal Aeron bus runs over **loopback** (endpoints on localhost /
same host), so it never touches the NIC — which is why single-host latency runs are
unaffected by any NIC/IRQ tuning. To put Aeron on the Solarflare card you need traffic
that is genuinely **remote** over the sfc link between two boxes.

**Prerequisites on each box:**
- Card bound to the in-tree `sfc` driver: `lspci -nn | grep -i solarflare`,
  `lspci -k -s <addr>` (→ `Kernel driver in use: sfc`). The in-tree `sfc` driver ships
  with the kernel and supports the X2522 on modern kernels — **no Onload needed for
  plain kernel UDP.**
- **Cabled** to the peer (direct DAC/fibre, or a switch). Confirm carrier:
  `ethtool sfc0 | grep -i 'link detected'` → `yes`, and `ip -br link show sfc0` shows
  `UP` + `LOWER_UP`. An uncabled port reads `!RUNNING` in `ifconfig` (flags without
  `RUNNING`) and carries nothing (`RX/TX packets 0`).

**Give the sfc link its own subnet** (not the management LAN — sharing it causes
routing ambiguity). The sfc interfaces come up with **no IP**, so assign one each end:
```bash
# scorilo
sudo ip addr add 10.10.10.1/24 dev sfc0 && sudo ip link set sfc0 up
# peer (duras)
sudo ip addr add 10.10.10.2/24 dev sfc0 && sudo ip link set sfc0 up
```
(Persist later via netplan / systemd-networkd once proven.) Sanity-check the wire:
`ping -I sfc0 10.10.10.2` from scorilo.

**Aeron channel URL** — `endpoint` = the *remote* address, `interface` = the *local*
sfc subnet, so Aeron binds to sfc0 rather than the management NIC:
```
aeron:udp?endpoint=10.10.10.2:40123|interface=10.10.10.0/24
```
`interface=` accepts an exact local IP or a subnet CIDR; it selects the local NIC that
owns a matching address. **Split the processes across the two boxes** so the flow is
genuinely remote (e.g. exchange on one, LH + market-maker on the other) — a same-host
endpoint is delivered via loopback and will *not* cross the card even with `interface=`
set.

**Kernel-UDP vs Onload:**
- **Plain kernel UDP over sfc** needs only driver + cable + IP. Good first baseline;
  do this before any Onload work.
- **Onload acceleration** (kernel bypass) is a separate, optional layer: run the media
  driver / app under `onload`. It's per-host (each end accelerates its own sockets;
  versions need not match across boxes) and needs a **current Onload build for that
  host's kernel** (e.g. duras 6.8 needs a fresh build from github.com/Xilinx-CNS/onload
  — an old 4.15 build won't compile against 6.8). Card AppFlex licence is per-adapter,
  so no relicensing when moving a card.

**Verify once traffic flows:** sfc rows in `/proc/interrupts` start climbing (and,
because the queues finally fire, `effective_affinity_list` migrates onto the steered
cores 0/1 — see the scorilo IRQ-steering caveat), and the Aeron logs show the sfc
endpoint connected.

---

## Multi-modal `lh d32` with kernel multicast — what we tried (status 2026-12-01)

**Symptom.** With Aeron multicast through the kernel (channels 1 and 2: stock NIC or SFC without
Onload), the `lh d32` distribution (two translations + two Aeron hops) is not a single peak:
about 18–25 µs, a dip near 29–31 µs, and a second hump at 34–36 µs (merged over a run it shows
three peaks and two valleys at about 18, 24 and 34 µs on scorilo; two main humps on duras). The
shape is visible in single intervals, so it is not an artefact of merging. Caveat for reading the
histograms: each interval's 99% zoom block has 10 bins about 3.4 µs wide, so peak positions are
only good to about ±2 µs.

**Where it does not occur.** Onload multicast (channels 3 and 4: d32 p99 about 13–15 µs, single
peak) and IPC (about 11 µs). So it comes from the kernel UDP multicast path, not from the
application, the JVM or the TCP leg.

| # | What we tried | Result |
|---|---|---|
| 1 | Onload on the Aeron daemons (channels 3 and 4) | **Removes it.** d32 p99 about 13–15 µs, unimodal. This is the working remedy. |
| 2 | Persistent NIC IRQ steering to cores 0–1 on duras (`bin/host/steer-nic-irqs.*`), and later on scorilo incl. the stock NIC `enp0s25` | Peaks stay. An early gain (d2z p99 48.6 → 40.6 µs) did **not reproduce** (d2z-2: 54.8 µs); run-to-run spread is larger than the effect, see "Redo results". In the unsteered boot of Nov 28 the NIC queues shared the media-driver core and made it worse. |
| 3 | Explicit multicast `interface=` in the channel | Needed for reproducibility only: without it the NIC the kernel picks for 224.0.1.1 depends on boot-time routing. Does not change the shape. |
| 4 | Dedicated media-driver threads (conductor 7, sender 26, receiver 27 on scorilo; `threading.mode=dedicated` and `pin.conductor/sender/receiver.to.cpu` in `daemons-aeron/config/config-170.properties`) | Peaks **remain** (s1z-2: d32 p99 46.3 µs vs 62.3 unsteered/shared; s2z: 50.5 µs). Sender and receiver are on node1 here. |
| 5 | Same, with sender and receiver on node0 (cores 8 and 9 isolated, `pin.sender.to.cpu=8`, `pin.receiver.to.cpu=9`) | s2z-2: d32 p99 50.4 → 36.8 µs, p50 25.1 → 17.2 µs, `sendto` tail (≥7 µs) 10× smaller. Still three humps, but lower and tighter: about 15, 22 and 28.5 µs (about 6.5 µs apart, equal spacing as expected for two hops each with an occasional penalty), vs 18, 24 and 34–36 µs on node1. **Socket placement matters; modality remains.** |
| 6 | bpftrace of the driver's `sendto`/`sendmsg`/`sendmmsg` (collector `sendto-hist.txt`) | Send takes 4–6 µs for about 90% of calls, 8 µs or more for about 2%, max 25 µs; receiver about 5 µs. **Unimodal.** The hypothesis "a send blocks the shared thread and delays the other direction" is rejected. |

**Evidence collected that rules out other causes**
- C-states: only cores 0 and 1 idle, and nothing latency-critical runs there (the loopback receive
  runs inline in `sendto`, on the sender/receiver core: `NET_RX` softirqs counted on core 7 on duras
  and on cores 26 and 27 on scorilo, with 17–25% sys time on those cores).
- Interrupt coalescing: the multicast loopback does not use NIC RX interrupts; `sfc1` fires about
  100 RX interrupts per 4 h.
- CPU frequency and temperature: hot cores at 3000 MHz throughout; 60 → 76 °C over 4 h with no change.
- Clocksource: `tsc` in every sample; no clocksource or thermal messages in the kernel log.
- JIT/GC: ex.d is flat for hours; GC is not involved (the one step seen, in d4z, was the
  `InternalTimer` midnight bug, fixed).

**Softirq and ksoftirqd results (s2z-3, sender/receiver on node0 cores 8 and 9)**
- NET_RX ran **100% inline** on cores 8 and 9 (1.41M and 0.47M runs, none in `ksoftirqd`); only the
  housekeeping cores 0 and 1 used `ksoftirqd` (about 0.2% of their runs). Deferral is ruled out.
- Raise-to-entry wait is under 1 µs for 99.99% of runs; run time is 1–3 µs (66% / 28% / 6%), only
  0.1% at 4 µs or more, max 19 µs. Unimodal, so the softirq is not the source of the humps either.
- The send syscall is 4–5 µs, unimodal. Send + inline softirq is therefore about 6.5 µs per hop,
  which is also the spacing of the humps.

**Current hypothesis: head-of-line queueing in the sender thread (not yet tested)**
- The market-maker sends a Buy and a Sell at the same instant (identical timestamps in the m-cache
  log). The second message of a pair waits for the first one's send + inline softirq on each hop
  (about 6.5 µs). With two hops a pair adds 0, 1 or 2 units: three humps about 6.5 µs apart, and
  about half the samples (first of the pair) in the first hump, which matches the weights.
- With Onload the send is about 1 µs, so the units collapse into one broad hump (d3z, d4z d32); with
  IPC there is no syscall at all.
- Tests, in order of cost:
  1. Add to the send trace a histogram of the gap between one `sendto` finishing and the next one
     starting on the same thread. Many starts within about 1 µs of the previous exit = queueing.
  2. Run the market-maker with one order per tick; if the humps collapse into one, the hypothesis holds.
  3. Compare the first and second order of a pair directly (timestamps in the lh/mm logs).

**Separate finding: a boot-dependent baseline on duras (not the cause of the humps)**
- From about Nov 28, every duras run (also the unsteered `d1z-2`) has about 27% of the TCP (`lh d21`)
  round trips about 8 µs slower (a second hump at 14–16 µs; before: about 2%), and ex.d p50 of
  about 2.0 µs instead of 1.3–1.7. Stationary within a run, so it is a property of the boot, not of
  steering or temperature. Steered-vs-unsteered comparisons across boots are not clean; only
  same-boot pairs are.
- First evidence on the clock: `turbostat` in `d1x` shows the six busy cores at about **3.93 GHz** (not
  4.7) with `PkgWatt` 64.9 W = the 65 W long-term limit (`PL1`), `no_turbo=0`, package 77–80 °C. The
  i7-9700 is power-limited. Whether the fast boots had a higher limit is unknown (no earlier data).
- Same-boot test: raise `PL1` live and rerun a short d3z (resets on reboot; watch `PkgTmp`, the
  package is already at 77–80 °C):
  `echo 80000000 | sudo tee /sys/class/powercap/intel-rapl:0/constraint_0_power_limit_uw`.
  If ex.d p50 drops from about 2.0 to about 1.4–1.5 µs, the power limit is the cause; the fix is in the BIOS.
- scorilo (E5-2683 v4, 2.1 GHz base, 3.0 GHz max turbo): the 3000 MHz shown for the hot cores is the
  requested clock (tickless cores cannot be sampled), not a measurement; use `turbostat` there too.

**Redo results (duras, Dec 1–2, with the timer/GC/collector fixes), p99 in µs, first 5 intervals dropped**

| Run | ex d | lh d10 | lh d21 | lh d32 | lh d30 | mm d10 | mm drt | d32 floor / p50 |
|---|---|---|---|---|---|---|---|---|
| d1x | 7.0 | 5.5 | 52.7 | 44.1 | 102.8 | 73.5 | 171.1 | 14.8 / 19.9 |
| d1y | 6.7 | 5.9 | 54.6 | 48.3 | 108.0 | 70.8 | 176.6 | 15.0 / 23.2 |
| d1z-2 | 6.3 | 5.1 | 31.0 | 51.3 | 86.7 | 68.2 | 152.6 | 16.7 / 27.0 |
| d2z-2 | 6.1 | 5.4 | 30.5 | 54.8 | 91.6 | 73.7 | 156.7 | 17.4 / 28.5 |
| d1x archived (Nov 22, fast boot) | 4.9 | 5.0 | 41.8 | 30.7 | 73.9 | 53.6 | 126.6 | 11.2 / 14.5 |
| d1z (Nov 29) | 5.3 | 4.6 | 26.5 | 36.1 | 63.4 | 53.9 | 116.5 | 11.2 / 19.0 |
| d2z (Nov 29) | 5.2 | 4.9 | 25.7 | 40.6 | 69.1 | 56.0 | 121.3 | 12.4 / 21.0 |

- Every run on the post-Nov-28 boot is 25–45% slower than the fast boots, including the fixed costs
  (ex d, lh d10). `lh d21` of x and y are equal on duras (both are the kernel loopback to a local address).
- Identical configurations vary a lot: d1z floor 11.2 vs 16.7 µs, d2z 12.4 vs 17.4 µs, and d1x has one broad
  hump while d1y (same kernel path, same channel) has three (16–18, 22 and 32 µs). The shape and the floor
  are not set by the configuration alone. The earlier "steering lowers d32 p99 by 30%" claim rests on the single
  best run and should not be used.
- scorilo (stock NIC or SFC without Onload, dedicated driver threads): s1z-2 (node1) 46.3, s2z (node1) 50.4,
  s2z-2 (node0) 36.8, s2z-3 (node0 again, with the softirq probes, machine at 78 °C instead of 64 °C at the
  start) 44.8 µs d32 p99; fixed costs of s2z-3 were also about 25% higher than s2z-2. So even on scorilo two
  identical runs differ by about 20%.
- Instrumentation results: `turbostat` shows the busy cores at 3.93–3.99 GHz at the 65 W limit (turbo enabled,
  75–82 °C) in every duras run, unchanged by a reboot; SMI count 0; clocksource `tsc`; no throttling or thermal
  messages; duras has 8 physical cores and no SMT. Kernel TCP (`x`, `y`) puts NET_RX softirqs on the hot cores
  2, 3 and 5; Onload does not. The kernel log shows only i915 display-poll workqueue warnings (`hogged CPU for
  >10000us`, on a housekeeping core) and occasional systemd daemon-reload/snap events.
- Transients: runs d1x (about 20:45), d1y (about 00:15), d1z-2 (about 06:14, until the end) and d2z-2 (about 10:30)
  each have a window of about 50 minutes or more where ex.d p50 is 20–40% higher (2.0 → 2.5–2.9 µs). Frequency,
  power, temperature, SMIs and the `top` samples show nothing. Cause unknown. Stopping unattended-upgrades,
  apt timers and snap refresh during runs is cheap and worth doing.
- Close time: `CONTINUOUS_BK CLOSE` is 14,400 s after the exchange starts and the imbalance events start 20 s
  earlier; the last one or two rows of d1x, d1y, d1z-2 and d2z-2 were in the close phase and were dropped.

**When the slow baseline started (from the kernel version in each run's `ProcessInfo` log line)**

| Runs | Kernel | `ex.d` p50 | `lh d21` above 12.5 µs (Onload TCP runs) |
|---|---|---|---|
| Nov 2–13 (`z` runs, also `x`/`y`) | 7.0.0-42 | 1.2–1.7 µs | about 2% |
| Nov 22 (`d1x`, `d1x-2`, `d1y`) | 7.0.0-43 | 1.4 µs | n/a (kernel TCP) |
| Nov 29 02:40 (`d1z-2`, unsteered) | 7.0.0-43 | 2.0 µs | 27% |
| Nov 29 – Dec 2 (all later runs, incl. after the Dec 2 reboot) | 7.0.0-44 | 1.9–2.3 µs | 26–27% |

The flip happened between Nov 22 23:31 and Nov 29 02:40 **on the same kernel (-43)**, so the kernel version is
not the cause. It also survives a reboot (`d3z-2`, Dec 2). Something else changed on duras in that week and
persists: candidates are a microcode or firmware update (`intel-microcode`, `linux-firmware` in
`/var/log/dpkg.log*`), a BIOS/power-limit change (PL1 is 65 W now; earlier value unknown), or the cooling.
Checks on duras: `grep -iE 'microcode|linux-firmware|tuned' /var/log/dpkg.log*`; for each boot in
`journalctl --list-boots`, `journalctl -b <id> -k | grep -iE 'microcode|mitigation'`; and
`grep . /sys/devices/system/cpu/vulnerabilities/*` (compare with the output from before, if saved).

**Prime suspect: the JDK build (found from the `JAVA VERSION` line in each run's log)**

| Runs | JDK | ex.d p50 | `lh d21` above 12.5 µs (Onload TCP) |
|---|---|---|---|
| duras Nov 2–13 | 21.0.12.1 | 1.2–1.7 µs | about 2% |
| duras Nov 22 | 21.0.13.0.3 | 1.4 µs | n/a (kernel TCP) |
| duras Nov 29 02:40 and everything after (incl. after the Dec 2 reboot) | **21.0.13.1** | 1.9–2.3 µs | 26–27% |
| scorilo, all runs Oct 30 – Dec 1 (kernels -38, -42 and -44) | **Temurin** 21.0.12.1+1 in `/opt/java` (not an apt package, never updated; a different vendor build) | 1.3–1.5 µs | n/a |

- The flip on duras coincides exactly with the JDK going from 21.0.13.0.3 to 21.0.13.1 (Nov 22–29). The kernel
  is excluded (duras was fast on -42 and -43, slow on -43 and -44; scorilo is fast on -44), and the reboot did not
  matter. `ex.d` is pure user-space code, so a JIT/runtime change fits better than a hardware cause.
- Confirm when it was installed (the earlier `grep` only looked for microcode/firmware/tuned and did not read
  rotated `.gz` logs): `zgrep -hE ' (install|upgrade) ' /var/log/dpkg.log* | grep -iE 'openjdk'` and
  `zcat -f /var/log/apt/history.log* | grep -iE 'Start-Date|openjdk'`.
- **Confirmed from `/var/log/dpkg.log` on duras:** `openjdk-21-jre-headless` went 21.0.12.1+1-1~26.04.4 (Oct 30) →
  21.0.13.0.3+1-1~26.04.1 (Nov 13 13:54) → **21.0.13.1+2-1~26.04.1 (Nov 28 13:42:46)**. The last run on the
  previous build was Nov 22 (fast); the first run after the Nov 28 upgrade is Nov 29 02:40 (slow). Scorilo still has
  a Temurin 21.0.12.1+1 under `/opt/java/jdk-21.0.12.1+1` (not apt-managed), which is NOT the Ubuntu build duras ran on Nov 2–13 (`21.0.12.1+1-1~26.04.4`). So the "scorilo stayed fast" comparison mixes vendor build and hardware, and the holds on scorilo protect nothing (no `openjdk-21` packages installed there).
- **The Nov 28 13:42–13:43 apt session was `unattended-upgrade`** (not you) and upgraded, besides the JDK:
  `libc6`, `libc-bin`, `libc-dev-bin`, `libc6-dev`, `locales`, `libc-gconv-modules-extra` from 2.43-2ubuntu2.4 to
  2.43-2ubuntu2.7, plus `cloud-init`, `needrestart`, `libgstreamer1.0-0`, `sos`, `python3-jwt` and `openjdk-8`.
  No kernel and no microcode that day. So there are **two suspects: the JDK (21.0.13.1+2) and glibc (2.4 → 2.7)**.
- A/B test (corrected): the exact earlier Ubuntu build can be fetched from Launchpad (`pull-lp-debs openjdk-21 21.0.12.1+1-1~26.04.4`, or the .deb files by hand) and unpacked with `dpkg-deb -x` into
  `/opt/jdk-21.0.12.1`, point `/usr/lib/jvm/java21` at it (keep the old link name), restart, and run a 1-hour d3z.
  If ex.d p50 returns to about 1.4 µs and the `d21` share to about 2%, the JDK is the cause; then pin the JDK
  package (`apt-mark hold`) or find the flag/behaviour that changed (JIT, GC, intrinsics).
  Copying the old JDK keeps duras's new glibc, so it tests the JDK alone. If nothing changes, glibc is the suspect.
  A reverse test is also possible on scorilo (never updated): upgrade only the JDK there, then only glibc, and run
  a short s2z after each; whichever raises ex.d p50 from about 1.4 to about 2.0 µs is the cause. Check
  `dpkg -l libc6 openjdk-21-jre-headless` on scorilo first.
- Also check whether the ~50-minute windows of higher ex.d (d1x about 20:45, d1z-2 about 06:14) coincide with
  unattended-upgrade sessions: `zcat -f $(ls -tr /var/log/apt/history.log*) | grep -E '^(Start-Date|Commandline)' | tail -40`
  and `/var/log/unattended-upgrades/unattended-upgrades.log`. To stop surprises during measurement:
  `sudo systemctl disable --now unattended-upgrades apt-daily.timer apt-daily-upgrade.timer` and
  `sudo apt-mark hold` the JDK and glibc packages (`libc6 libc-bin libc-dev-bin libc6-dev locales libc-gconv-modules-extra`).

**A/B result (Dec 2): the JDK is NOT the cause.** `d4z-2` ran on Temurin 21.0.12.1 (the build that is fast on scorilo) and
is exactly as slow as `d4z` on Ubuntu 21.0.13.1: ex.d p50 1.8–1.9 µs, 26% of `lh d21` above 12.5 µs, p99 5.7 / 5.0 / 30.8 /
15.4 / 55.4 / 35.7 / 91.7 µs (vs 5.7 / 5.0 / 25.6 / 15.0 / 48.8 / 33.1 / 83.7). Remaining suspects for the Nov 22–29 flip:
- glibc 2.43-2ubuntu2.4 → 2.7 (same unattended-upgrade session). Check scorilo's `dpkg -l libc6`: if scorilo already has 2.7
  and is fast, glibc is cleared too. Otherwise test the old glibc on duras (Launchpad debs, or a temporary downgrade).
- A persistent firmware/BIOS setting that changed around the Nov 28 reboot (it survived the Dec 2 reboot): memory speed/XMP,
  package power limits (PL1 is 65 W now), turbo/"multi-core enhancement". Checks: `sudo dmidecode -t memory | grep -iE 'speed'`,
  `journalctl --list-boots` (an unclean end of the boot before Nov 28 suggests a power loss and possible CMOS/BIOS reset), and
  the live PL1 test (`echo 80000000 | sudo tee /sys/class/powercap/intel-rapl:0/constraint_0_power_limit_uw`).
  The slowdown (ex.d 1.4 → 1.9 µs, ×1.36) is larger than the clock difference alone (4.6 → 3.95 GHz, ×1.16), which points at
  memory as well as clock.

**glibc cleared too (Dec 2).** scorilo got glibc 2.43-2ubuntu2.7 on Nov 29 06:05, and all its Dec 1 runs on it are fast
(ex.d p50 1.3–1.5 µs). So neither of the Nov 28 package changes explains duras.

**Leading suspect now: a BIOS/power setting on duras that changed while it was powered off Nov 23 → Nov 28.**
- `journalctl --list-boots` on duras: the last fast boot ended Mon Nov 23 02:44; the next boot started Sat Nov 28 12:58
  (5 days off). Every boot from then on is slow, including the Dec 2 reboots. A board from 2019 (BIOS 1.1.3, 08/12/2019)
  with a weak CMOS battery loses its settings when unplugged, which brings back Intel defaults such as PL1 = 65 W.
- Memory is not it: one DIMM (`HMA81GU6JJR8N-VK`, 8 GB DDR4-2666) at its rated 2666 MT/s. (Single channel is a general
  bandwidth/latency limit of this box, but it did not change.)
- Under a package power limit the core clock and the uncore (ring/LLC) clock both drop, which fits a slowdown larger than
  the core clock ratio alone (ex.d ×1.36 vs about ×1.16).
- Checked Dec 2: the Nov 23 boot ended with a clean `systemd-poweroff`, and the Nov 28 boot read a correct RTC time
  (`PM: RTC time: 12:57:59, date: 2026-11-28`), so the CMOS did **not** lose power: a BIOS reset is unlikely (unless settings
  were changed by hand). Still open: microcode or other boot differences (diff the kernel logs of boot -5 and -4), and
  environment (ambient temperature, dust, fan): at a fixed 65 W a hotter chip leaks more and clocks lower.
- Kernel-log diff of boot -5 (Nov 22, fast) vs -4 (Nov 28, slow): mitigations identical, no microcode messages in either,
  ACPI/EFI lines differ only in addresses. Two real differences, both about memory, only in the slow boot:
  `[onload] unable to allocate huge page, using standard pages instead` and `tcp_helper_rm_alloc: Unable to create packet
  buffer hugetlb allocator`, and `Activated swap swap.img.swap - /swap.img`. So on the fast boot huge pages were available
  (Onload packet buffers on huge pages) and swap was apparently not active. Next: compare current `/proc/meminfo` HugePages,
  `vm.nr_hugepages`, `swapon --show`, `tuned-adm active/verify`, and where hugepages were configured before.
  Result (Dec 2): no huge pages are reserved now (`vm.nr_hugepages = 0`) and none were pre-allocated on the fast boot either;
  swap is active but unused (0 B); TuneD `madrigal-lowlat` is active and verifies. Caveat: boot -5 only ran kernel-TCP runs
  (d1x/d1y), so Onload never created a stack there and could not have logged the warning. Both lines are probably just
  a difference in what ran. **Confirmed:** boot -9 (Nov 12, fast, Onload runs) logs the same `Activated swap` and Onload
  `unable to allocate huge page` lines. So there is no configuration difference in the kernel logs between fast and slow boots.
  Side finding: Onload and the JVMs (`-XX:+UseLargePages`) have never had huge pages on duras; reserving about 1–1.5 GB
  (`vm.nr_hugepages`) is a separate improvement worth trying, and it ties in with the restart-variability test.
- Original checks: did the boot before Nov 28 end cleanly (`journalctl -b -5 -n 8 --no-pager`), and does the Nov 28 boot show a
  reset clock (`journalctl -b -4 -k --no-pager | grep -iE 'rtc|clock|firmware bug' | head`).
- Test (between runs): raise PL1 live, confirm with `turbostat` that `Bzy_MHz` rises above about 4.4 GHz and `PkgWatt` above
  65 W with `PkgTmp` staying below about 90 °C, then run a 1-hour d3z. If ex.d p50 returns to about 1.4 µs, fix it in the
  BIOS (power limits / multi-core enhancement, and replace the CMOS battery) or with a systemd oneshot like the IRQ steering.

**BREAKTHROUGH (Dec 3): a lower, fixed clock removes the slow baseline.** `d4z-3` ran with the clock pinned at 3.6 GHz
(`intel_pstate` `min_perf_pct = max_perf_pct = 75`): 45–47 W, 61–68 °C, well below the 65 W limit. Compared with `d4z-2`
(same config and JDK, default settings: 3.93–4.0 GHz, at the 65 W limit, 75–82 °C), over the same number of rows:

| | ex.d p50 | `lh d21` > 12.5 µs | p99 ex d / lh d10 / lh d21 / lh d32 / lh d30 / mm d10 / mm drt (µs) |
|---|---|---|---|
| d4z-3, 3.6 GHz fixed, 46 W | **1.6 µs** | **3%** | 5.3 / 4.1 / 23.6 / 15.5 / 46.8 / 34.3 / 84.0 |
| d4z-2, about 3.95 GHz at the 65 W limit | 1.9 µs | 26% | 6.0 / 5.0 / 31.3 / 16.4 / 57.3 / 38.9 / 94.6 |
| d4z, Nov 8 (fast boot) | 1.5 µs | 2% | 4.7 / 3.9 / 23.4 / 12.9 / 43.2 / 28.3 / 74.4 |

The floors (minimums) are about 10–15% higher at 3.6 GHz, as a slower clock should give, but the typical values and
tails are back to the fast-boot level and the 27% second hump of `d21` is gone. So the slow state is not "a slower CPU";
it appears when the CPU runs **at its power (and electrical current) limit**: the firmware then keeps changing the clock
to hold 65 W (limit-reason log showed PL1, max-turbo, "Other"/current and turbo-transition attenuation), and each
frequency/voltage change briefly stalls the cores. Why the machine was below the limit before Nov 28 is still unknown
(room temperature and leakage would be enough: at a fixed 65 W a warmer chip has less clock headroom).
**Caveat (user, Dec 3):** d4z-3 ran right after duras had been shut down to cool and with the room thermostat turned down a few
degrees, so the fixed clock and the cooler conditions are confounded. Controlled test needed: same day, same room, a
default-settings run and a fixed-clock run back to back (and ideally in the reverse order too), with `turbostat` and the
limit-reason log in both.

Next:
1. Confirm with the limit-reason log: clear it (`sudo wrmsr -p 3 0x64f 0`) at the start of a default-settings run and of a
   fixed-clock run, read it at the end (`sudo rdmsr -p 3 0x64f`): PL1/Other bits expected only in the default run.
2. Find the highest fixed clock that stays clearly below 65 W and the current limit (try 3.8 GHz: `max_perf_pct`/`min_perf_pct`
   = 81; check `PkgWatt` < about 58 W and that the log stays clean).
3. Make it persistent in the TuneD profile (`[cpu]` `min_perf_pct`/`max_perf_pct`) instead of `100`, and rerun the data set
   with it. A fixed clock below the limit is the usual low-latency practice: stable frequency matters more than peak frequency.

**Controlled test (Dec 3–4) REFUTES the power-limit explanation.** Back to back, same room: `d4z-a` default (65 W, 4.0 GHz,
80 °C, limit log: PL1 + electrical + max-turbo) and `dz4-b` fixed 3.6 GHz (47 W, 58–69 °C, limit log **empty for the whole
run**). Both are slow: ex.d p50 2.2 / 2.1 µs, `lh d21` above 12.5 µs 26% / 28%, p99 7.1/6.5/31.0/18.8/64.0/40.5/99.0 vs
6.2/6.6/31.7/20.7/60.1/40.9/100.9. So the slow state happens without any clock adjustment or power/current limit.
Re-reading `d4z-3`: it was **not** fast from the start. Its first 7 rows were slow (d21 share 59, 57, 36, 43, 31, 32, 16%),
then it flipped to fast at about 00:45 and stayed fast (2–4%, ex.d 1.6 µs) to the end. Nothing in the GC logs marks the flip
(regular proactive major GCs every 5 minutes in all JVMs).

**Current picture:** the system has two long-lived modes, fast (ex.d p50 about 1.4–1.6 µs, d21 share about 2%) and slow
(about 1.9–2.3 µs, about 26%), and it flips between them at unpredictable times, for tens of minutes or hours (the ~50-minute
"transients" of d1x, d1y, d1z-2, d2z-2, d3z-2 are such flips). Before Nov 28 it was almost always fast, since then almost always
slow. Several processes (exchange, lh) change at the same moment, so the cause is shared, not per-process (not GC).
Consequences: single-run A/B comparisons cannot clear or confirm anything; the JDK and glibc "clearings" are weaker than
stated (one run each) and need repeats. Candidates for a shared, long-lived, unpredictable state: the uncore/ring (LLC)
clock chosen by the firmware, and the physical memory placement (the planned restart-variability test). Next checks:
`sudo rdmsr -p 0 0x620` (ring ratio limits, min/max), whether `turbostat --show UncMHz` reports a value on this CPU, and
pinning the ring ratio (min = max) for a series of runs.

**ROOT CAUSE OF THE "SLOW BASELINE" (Dec 5): the sysinfo collector itself.** `d4z-c` and `d4z-d` are the same run
back to back, `-c` with `bin/collect-sysinfo.sh`, `-d` without:

| | ex.d p50 | `lh d21` > 12.5 µs | p99 ex d / lh d10 / lh d21 / lh d32 / lh d30 / mm d10 / mm drt (µs) |
|---|---|---|---|
| d4z-c, with collector | 2.1 µs | 27% | 6.7 / 6.1 / 30.9 / 16.9 / 58.8 / 38.7 / 94.7 |
| **d4z-d, no collector** | **1.45 µs** | **2%** | **4.8 / 4.0 / 23.0 / 13.7 / 43.9 / 30.6 / 74.9** |
| d4z, Nov 8 (no collector) | 1.5 µs | 2% | 4.7 / 3.9 / 23.4 / 12.9 / 43.2 / 28.3 / 74.4 |
| d4z-e, no collector (Dec 5, repeat) | 1.55 µs | 2% | 4.9 / 4.1 / 22.5 / 14.6 / 43.6 / 31.6 / 74.4 |
| d4z-f, with collector (Dec 5, repeat) | 1.95 µs | 26% | 6.5 / 5.6 / 29.6 / 17.9 / 55.7 / 40.8 / 95.2 |

Order on Dec 5 was with (c), without (d), without (e), with (f), so time of day and run order are excluded.

The history fits exactly: every duras run without the collector (all Nov 2–22 runs, `d4z-d`) is fast; every run with it
(from the first collector run, `d1z-2` on Nov 29 02:40, onwards) is slow. `d4z-3` "flipped" to fast at about 00:45:
its collector had been started with a 3600 s window and stopped at 00:38:38. So the "Nov 28 flip", the JDK/glibc/BIOS/
power-limit suspects and the "two modes" were all this. Even the first, simplest collector (per-minute `top -H`, copies of
`/proc/interrupts`, `/proc/softirqs`, `/proc/stat`, thread snapshots, a `sleep 1` loop, all pinned to cores 0–1) caused it,
so the later bpftrace/turbostat/rdmsr additions are not required for the effect. scorilo (32 cores) shows no clear effect.

Consequences:
- All duras numbers measured with the collector (Nov 29 – Dec 5) carry this penalty; compare them only with each other.
  The kernel-multicast humps in `d32` predate the collector (Nov 8–22 runs) and are a separate, real effect.
- For measurement runs, do not run the collector. Use it only in separate diagnostic runs.
- The mechanism matters beyond the lab (any monitoring agent on a housekeeping core could do the same). Bisect it with
  short runs, one collector part at a time: (1) only the `sleep 1` loop, (2) plus the `/proc` copies, (3) plus `top -H`,
  (4) plus the thread snapshots (`taskset -pc` per thread), (5) the bpftrace traces, (6) `turbostat`/`rdmsr` (they send IPIs
  to every CPU, including the isolated ones).

**6-hour stability run (`d4z-g`, Dec 5, no collector, close time raised to 6 h, `warmup_cnt = 0`): no degradation.**
After warm-up every row is the same for 5 hours: ex.d p50 1.52–1.67 µs, `lh d21` above 12.5 µs 1–4%, ex.d p99 4.6–5.3,
`d21` p99 21–26 µs. The live set after each major GC stays at 16–24 MB in every JVM (no growth). Warm-up: ex.d and `d21`
settle by about row 6 (about 50 minutes, 1 hour after start); `d32` p99 keeps improving slowly, from about 15 µs in the
first stable hour to about 12 µs from hour 3 on, and `mm d10` p99 from about 31 to 27 µs. So drop the first 6 rows (not 5),
and keep in mind that `d32` and `mm d10` p99 are 10–20% higher in runs shorter than about 3 hours. The earlier "degradation
after some hours" was the `InternalTimer` midnight bug (fixed) and the collector windows.

**JDK selection on both hosts (decided Dec 2):** two JDKs are installed side by side, chosen with symlinks only
(`common/bin/setenv.sh` always uses `JAVA_HOME=/usr/lib/jvm/java21`):
- `/usr/lib/jvm/java21-temurin` → `/opt/java/jdk-21.0.12.1+1` (fixed Adoptium tarball, never touched by apt)
- `/usr/lib/jvm/java21-ubuntu` → `java-21-openjdk-amd64` (apt package, upgraded automatically by unattended-upgrade)
- `/usr/lib/jvm/java21` → `java21-temurin` (the default for measurements)

Switch (machine-wide, affects every process started afterwards): `sudo ln -sfn java21-ubuntu /usr/lib/jvm/java21`,
and back with `sudo ln -sfn java21-temurin /usr/lib/jvm/java21`. The start output always prints
`JAVA_HOME = /usr/lib/jvm/java21`, so check `ls -l /usr/lib/jvm/java21` or the `JAVA VERSION` line of each log to
know which build ran. Do not measure on the Ubuntu JDK while unattended-upgrade may replace it. Java 8 was removed
from both hosts.

**Other open items**
- The node0 run (s2z-2) showed the socket hop to the NIC contributes (about 25% of d32 p99) but is
  not the cause of the humps.
- Practical advice meanwhile: use Onload (channels 3/4) or IPC when single-peak latency matters.
- **Planned test (after the full d/s data set is collected): run-to-run variability / memory placement.**
  Identical configurations differ by up to about 35% on the d32 floor and p99 between runs (d2z: floor
  12.4, 15.8, 17.4 µs; d1z: 11.2, 16.4 µs), while each run is stable inside itself. That points at
  something fixed when the processes start, for example the physical placement of the 4 KB pages of the
  Aeron buffers and the JVM heap (`Large Page Support: Disabled` in every GC log; no hugepages configured).
  Test: restart the processes 4–5 times without rebooting and run 30 minutes each, same config (d1z or
  d2z), and compare d32 floor/p50/p99 and the `lh d21` share above 12.5 µs. If the floor moves between
  restarts, placement matters; then try hugepages (`vm.nr_hugepages`, JVM `-XX:+UseLargePages` actually
  enabled, and check whether the Aeron term buffers can live on hugetlbfs) and repeat the restarts.
  A restart-to-restart spread also sets the noise floor for judging any other change (steering, thread
  layout, power limit): effects below it cannot be claimed.

## Measurement matrix and run checklist (redo with the fixes: timer midnight bug, GC logs, collector)

Run name = server (d), Aeron channel (1–6), TCP leg (x/y/z). Settings per component:

| Part | Setting |
|---|---|
| Channel 1 | `multicast.channel=...|interface=192.168.1.0/24` (stock NIC), `USE_LOOPBACK=0` |
| Channel 2 | `interface=10.10.10.0/24` (SFC, no Onload), `USE_LOOPBACK=0` |
| Channel 3 | `interface=10.10.10.0/24`, daemons under Onload: `USE_LOOPBACK=1` (EF_MCAST_SEND=3, HW_LOOP=0) |
| Channel 4 | same, `USE_LOOPBACK=2` (HW loopback: EF_MCAST_RECV_HW_LOOP=1, EF_CTPIO=0, EF_PIPE=0) |
| Channel 5 | IPC with Onload daemons: `use.ipc.loopback=true` and `USE_LOOPBACK=3` (EF_PIPE=1, EF_MCAST_SEND=0) |
| Channel 6 | IPC, plain daemons: `use.ipc.loopback=true`, `USE_LOOPBACK=0` |
| TCP x | `USE_ONLOAD=0`, lh/exchange `connection.info` = `192.168.1.160:7400` (stock NIC) |
| TCP y | `USE_ONLOAD=0`, `10.10.10.162:7400` (SFC address, kernel) |
| TCP z | `USE_ONLOAD=1`, `10.10.10.162:7400` |

Runs to redo on duras: d1x, d1y, d1z, d2z, d3z, d4z, d5z, d6z, d6x, d6y (about 4 h each).

Per run:
1. Set the three things that must agree: `common/config.properties` (`use.ipc.loopback` and
   `multicast.channel`), `USE_LOOPBACK`/`USE_ONLOAD` (environment or `setenv.sh`), and the lh/exchange
   `connection.info` address. Then check the logs of the first minute (env, channel, address) before leaving it.
2. Restart everything. **Do not run the collector during measurement runs** (it causes the slow state, see "ROOT CAUSE");
   for a separate diagnostic run, start it after the daemons so the pid is found:
   `sudo taskset -c 0,1 ./collect-sysinfo.sh ./sysinfo-<run> 14400 60 < /dev/null > /dev/null 2>&1 &`
   (`bpftrace`, `turbostat` and root needed; the 14400 s window can run past the exchange 4 h close, see step 3).
3. **Stop before the 4 h close**: `CONTINUOUS_BK CLOSE` fires 14,400 s after the exchange starts (the
   close-imbalance events begin about 20 s earlier). Stop the processes at about 3 h 55 min, or drop the
   last partial interval. Midnight is no longer a problem (InternalTimer fix).
4. Compare only runs of the same boot; record `turbostat` (Bzy_MHz, PkgWatt) and the power-limit
   lines of `cpu-freq-start.txt` to detect a power or clock change between boots.
5. Analyse with p99 (median of intervals, first 6 dropped; with `warmup.count=6000` in `common/config.properties` the warm-up is already
   discarded in the application), and cut rows at any step in ex.d p50. Since Dec 6 every process also writes the complete interval
   histograms to `logs/<reporter>-<time>.hlog` (HdrHistogram log, nanoseconds, any percentile or merge computed offline); report them with
   `python tools/hlog-report.py RUN_DIR -o report.html` (tables, percentile curves, latency distribution, per-interval stability; no dependencies).
   The analysis scripts live in `tools/` of the [opus-1-results](https://github.com/A-Cappella-dot-Net/opus-1-results) repository; run these commands from there.
   The end of the warm-up is detected per metric from the per-interval p50/p90/p99 (typically 50–85 min), so no fixed row count is needed.
   Runs whose processes are split over duras and scorilo (for example `ds1y`: lh, market-maker and the driver on duras, the exchange on
   scorilo; the TCP leg between hosts goes to scorilo's `192.168.1.170` for x or `10.10.10.172` for y) keep each host's logs in its own folder,
   `logs-<run>-d` and `logs-<run>-s`; both scripts take the common name `<run>` and merge the folders, whichever processes each holds.
   To put the same metric of several runs into one graph use `python tools/hlog-overlay.py d1z d2z --metric lh.d32 --root C:/temp -o overlay.html`
   (runs are picked on the page, and a slider cuts both graphs at the same latency).
   **Decision (Dec 10):** in both scripts the percentile and latency-distribution graphs use post-warm-up samples only; including the
   warm-up in the percentile graph was tried and rolled back. Only the stability-over-time graphs show the warm-up.

### Outliers in the `d1x` runs (2026-12-29 to 2027-01-01)

Setting: all processes on duras (i7-9700, 7.5 GiB RAM), multicast over the stock NIC, no Onload; 3 h runs. Figures are
from `tools/hlog-report.py` (warm-up excluded as it detects it; 11,000-20,000 samples per metric, so p99.99 and the
maximum rest on one or two samples). `mm.drt` is not in the report by default: add `--metrics market-maker.drt`.

**Conclusions**

- **The histogram window flip ran on the measuring thread** and was the largest source of spikes. Every call site records
  before it sends the message on, so the delay showed up in the next leg. Moving the flip to the reporter thread lowers
  `mm.drt` p99.9 and `lh.d21` p99.99 at both heap sizes (`lh.d21` p99.9 clearly only at 400M); p99 and the median do not move.
- **A 400M heap lowers p99** (`mm.drt` from about 135 to about 95 µs) **and p99.9**, and `mm.d10` p99.99 from about 220 to 100 µs.
  Why is not known (see the open items).
- **The published results were measured with the flip on the measuring thread**, so their high percentiles and maxima are
  probably higher than the system itself would give.
- Rest comparisons on p99 and p99.9, over several runs. p99.99 and max vary too much between identical runs.
- Medians differ by several µs between identical runs (`mm.drt` p50 63-73 µs across the runs), so a median shift of that
  size in one run means nothing. This also accounts for the higher `lh.d32` median first seen in `d1x-3` and `d1x-4`.

| µs, range over the runs | 100M, flip on measuring thread (`d1x`, `-0`, `-00`, `-1`) | 100M, flip on reporter (`d1x-6*`) | 400M, flip on measuring thread (`d1x-2`, `-3`) | 400M, flip on reporter (`d1x-7*`) |
|---|---|---|---|---|
| mm.drt p50 | 63-71 | 64-73 | 64-71 | 63-72 |
| mm.drt p99 | 126-182 | 134-137 | 92-103 | 92-100 |
| mm.drt p99.9 | 266-336 | 237-262 | 279-297 | 163-204 |
| mm.drt p99.99 | 393-442 | 284-405 | 400-422 | 255-421 |
| mm.drt max | 478-623 | 328-930 | 414-517 | 265-427 |
| lh.d21 p99 | 42-63 | 44-45 | 27-29 | 25-31 |
| lh.d21 p99.9 | 96-159 | 89-96 | 109-142 | 75-84 |
| lh.d21 p99.99 | 222-250 | 106-119 | 161-186 | 99-133 |
| lh.d32 p99.9 | 58-66 | 42-65 | 56-65 | 40-47 |
| mm.d10 p99.9 | 97-107 | 92-98 | 87-89 | 64-80 |
| mm.d10 p99.99 | 171-221 | 220-227 | 129-145 | 100-105 |

**Runs**

| run | heap | histogram flip on | notes |
|---|---|---|---|
| `d1x` | 100M | measuring thread | the published run (2026-12-08) |
| `d1x-0` | 100M | measuring thread | repeat of d1x |
| `d1x-00` | 100M | measuring thread | repeat of d1x |
| `d1x-1` | 100M | measuring thread | safepoint log, slow-sample record |
| `d1x-2` | 400M | measuring thread | safepoint log, slow-sample record |
| `d1x-3` | 400M | measuring thread | as d1x-2, plus reused histograms and unpinned reporter |
| `d1x-4` | 400M | reporter thread | safepoint log, slow-sample record |
| `d1x-5` | 400M | reporter thread | safepoint log |
| `d1x-6` | 100M | reporter thread |  |
| `d1x-66` | 100M | reporter thread | first called d1x-7 |
| `d1x-666` | 100M | reporter thread |  |
| `d1x-6666` | 100M | reporter thread |  |
| `d1x-7` | 400M | reporter thread |  |
| `d1x-77` | 400M | reporter thread |  |
| `d1x-777` | 400M | reporter thread |  |
| `d1x-7777` | 400M | reporter thread |  |

Heap "100M" is `HEAP_SIZE=100M`, `SOFT_HEAP_SIZE=50M` (as committed in `common/bin/setenv.sh`); "400M" is 400M for both,
set by editing that file for the run. From `d1x-3` on, the three stats reporters run on CPUs 0-1. From `d1x-6` on, GC
logging is the plain `-Xlog:gc:file=` again.

**All runs (µs)**

| run | heap | mm.drt p50 | mm.drt p99 | mm.drt p99.9 | mm.drt p99.99 | mm.drt max |
|---|---|---|---|---|---|---|
| `d1x` | 100M | 62.6 | 126 | 266 | 428 | 623 |
| `d1x-0` | 100M | 64.0 | 182 | 327 | 393 | 478 |
| `d1x-00` | 100M | 70.8 | 133 | 336 | 442 | 506 |
| `d1x-1` | 100M | 63.4 | 129 | 336 | 404 | 527 |
| `d1x-2` | 400M | 63.8 | 92.3 | 279 | 400 | 414 |
| `d1x-3` | 400M | 70.6 | 103 | 297 | 422 | 517 |
| `d1x-4` | 400M | 69.1 | 95.1 | 169 | 252 | 253 |
| `d1x-5` | 400M | 64.2 | 93.2 | 175 | 260 | 263 |
| `d1x-6` | 100M | 64.1 | 135 | 242 | 335 | 411 |
| `d1x-66` | 100M | 69.4 | 136 | 243 | 284 | 346 |
| `d1x-666` | 100M | 72.6 | 137 | 237 | 301 | 328 |
| `d1x-6666` | 100M | 63.9 | 134 | 262 | 405 | 930 |
| `d1x-7` | 400M | 64.4 | 100 | 204 | 421 | 427 |
| `d1x-77` | 400M | 64.6 | 95.8 | 180 | 262 | 265 |
| `d1x-777` | 400M | 62.6 | 92.1 | 163 | 255 | 274 |
| `d1x-7777` | 400M | 72.1 | 97.8 | 198 | 261 | 271 |

| run | heap | lh.d21 p99 | lh.d21 p99.9 | lh.d21 p99.99 | lh.d32 p50 | lh.d32 p99.9 | lh.d32 p99.99 |
|---|---|---|---|---|---|---|---|
| `d1x` | 100M | 42.2 | 96.1 | 229 | 14.4 | 58.4 | 70.4 |
| `d1x-0` | 100M | 62.9 | 119 | 246 | 15.2 | 58.7 | 77.1 |
| `d1x-00` | 100M | 42.4 | 159 | 250 | 16.8 | 63.9 | 93.1 |
| `d1x-1` | 100M | 42.1 | 106 | 222 | 15.0 | 65.9 | 173 |
| `d1x-2` | 400M | 26.8 | 109 | 186 | 14.9 | 55.9 | 85.1 |
| `d1x-3` | 400M | 29.2 | 142 | 161 | 16.9 | 65.4 | 145 |
| `d1x-4` | 400M | 25.6 | 79.0 | 104 | 16.6 | 42.4 | 45.8 |
| `d1x-5` | 400M | 26.7 | 77.1 | 106 | 14.9 | 41.0 | 53.7 |
| `d1x-6` | 100M | 44.1 | 94.7 | 107 | 15.2 | 47.4 | 113 |
| `d1x-66` | 100M | 45.0 | 96.1 | 106 | 16.5 | 45.3 | 146 |
| `d1x-666` | 100M | 44.4 | 88.6 | 119 | 16.9 | 41.9 | 49.8 |
| `d1x-6666` | 100M | 44.6 | 94.7 | 110 | 14.8 | 64.8 | 226 |
| `d1x-7` | 400M | 30.6 | 84.2 | 133 | 15.3 | 46.7 | 118 |
| `d1x-77` | 400M | 26.8 | 74.6 | 99.3 | 15.5 | 44.3 | 64.3 |
| `d1x-777` | 400M | 25.3 | 77.6 | 101 | 14.8 | 40.4 | 47.6 |
| `d1x-7777` | 400M | 26.4 | 80.1 | 99.1 | 17.3 | 45.2 | 79.4 |

| run | heap | mm.d10 p99.9 | mm.d10 p99.99 | lh.d10 p99.9 | ex.d p99.9 | ex.d p99.99 |
|---|---|---|---|---|---|---|
| `d1x` | 100M | 97.3 | 198 | 14.9 | 16.9 | 34.0 |
| `d1x-0` | 100M | 98.8 | 193 | 14.9 | 17.0 | 28.2 |
| `d1x-00` | 100M | 107 | 171 | 12.4 | 11.8 | 28.2 |
| `d1x-1` | 100M | 102 | 221 | 14.5 | 10.1 | 25.3 |
| `d1x-2` | 400M | 89.2 | 145 | 12.4 | 7.0 | 17.6 |
| `d1x-3` | 400M | 86.9 | 129 | 11.2 | 14.1 | 50.7 |
| `d1x-4` | 400M | 70.6 | 96.7 | 10.9 | 6.4 | 22.1 |
| `d1x-5` | 400M | 70.6 | 147 | 12.5 | 6.9 | 18.4 |
| `d1x-6` | 100M | 91.8 | 220 | 14.3 | 30.4 | 65.7 |
| `d1x-66` | 100M | 93.4 | 226 | 14.1 | 17.3 | 25.2 |
| `d1x-666` | 100M | 94.1 | 223 | 13.9 | 14.1 | 26.0 |
| `d1x-6666` | 100M | 98.1 | 227 | 14.5 | 29.4 | 77.4 |
| `d1x-7` | 400M | 79.8 | 105 | 12.0 | 18.7 | 40.4 |
| `d1x-77` | 400M | 64.1 | 101 | 11.3 | 6.9 | 24.3 |
| `d1x-777` | 400M | 66.4 | 100 | 11.8 | 7.5 | 22.4 |
| `d1x-7777` | 400M | 70.9 | 100 | 14.0 | 6.8 | 13.9 |

**Everything we tried**

| Tried | Runs | Result | Kept? |
|---|---|---|---|
| Safepoint logging (`-Xlog:async -Xlog:gc*,safepoint`) | `d1x-1` to `d1x-5` | safepoints are not a main cause | no, plain GC logging again |
| Record every sample > 100 µs with its wall-clock time (`-slow.csv`) | `d1x-1` to `d1x-4` | showed the spikes at the window flips | no; git stash "record slow samples" |
| Heap 400M instead of 100M | `d1x-2` on | better p99 and p99.9 | not committed; decide per run |
| Heap 1G | first `d1x-2` attempt | does not fit: 9 JVMs swapped (2.6 GiB of swap), run discarded | no |
| Reuse the histograms at each flip (`LatencyRecorder`) | `d1x-3` on | no change in the flip spikes by itself | yes |
| Move `StatsReporter` off the pinned CPU it inherits (CPU 6 in the market maker) | `d1x-3` on | never measured on its own | yes (see below) |
| Flip the histograms on the reporter thread | `d1x-4` on | fixes the largest spikes | yes |

The unpinning was removed once and restored before any run without it. It is kept because the reporter now does the flip:
on the CPU of the busy-spinning thread, waking it could delay the very message that completed the window (expected, not
measured).

**Checked with the slow-sample record (`d1x-1`, `d1x-2`, `d1x-4`; `ex.d` and GC logs also from the earlier `d6z` run)**

| Checked | Result |
|---|---|
| Exchange processing | not the source of the large spikes (`d6z` `ex.d` max 25 µs) |
| GC allocation stalls, time in GC (`d6z`) | no stalls; lh in a GC cycle 0.05% of the time |
| Safepoints vs slow samples | only a few % of slow samples overlap one at 100M, none at 400M; none of those > 500 µs |
| GC cycles vs slow samples | at most ~15% of slow samples end inside one |
| Heap 100M vs 400M (`d1x-1` vs `d1x-2`) | samples > 100 µs 1104 to 548, > 200 µs 174 to 92; lh GC cycles 134 to 30 |
| Window flip times vs slow samples (`d1x-1`, `d1x-2`) | 75-83% of samples > 400 µs within 50 ms of a flip |
| `d1x-3` vs `d1x-2` (reuse + unpinned reporter) | > 200 µs 92 vs 92, > 400 µs 12 vs 16: flips still ~48% of > 200 µs |
| `d1x-4` vs `d1x-3` (flip on reporter) | > 200 µs 92 to 33, > 400 µs 12 to 0, share of > 200 µs at a flip 48% to 3% |

**Open**

- Why the larger heap helps. Hypotheses, none tested: ZGC load-barrier work in the hot threads after a cycle, caches
  displaced by the GC threads, per-thread handshakes (not logged). Hardware counters on the hot cores would tell.
- A few large spikes are not at a flip and fall about 1 ms after a whole second (the four largest in `d1x-4`).
- `d1x-6666` has one `mm.drt` sample of ~930 µs that coincides with an `lh.d32` sample of 815 µs; cause unknown.
- A possible small median cost of the change: the ranges overlap. Alternating old and new builds would settle it.

## Notes / gotchas

- `nohz_full` only keeps a core tickless with **≤1 runnable task**; two busy-spin
  threads on one core defeat it (and reintroduce ~1 scheduler-quantum spikes).
- GC was never the STW culprit (ZGC STW ≤108 µs); the residual sub-ms tail on duras
  was safepoint time-to-safepoint. Cutting GC/safepoint frequency (bigger heap) is
  the next lever, separate from isolation.
  Superseded for the `d1x` runs: see "Outliers in the `d1x` runs" (measurement flip and heap size, not safepoints).
- `tsc=reliable` (from `network-latency`) is only safe on hosts whose TSCs are really
  synchronized (duras, single socket). On multi-socket scorilo the BIOS leaves a
  per-boot TSC offset between sockets that only the kernel's sync test repairs — see
  "TSC skew between sockets".
- `/proc/cmdline` is the source of truth for what's active — not `/etc/default/grub`,
  since TuneD composes several sources.
