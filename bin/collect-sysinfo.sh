#!/bin/bash

#############################################
# Collects system-level evidence while a latency experiment runs: NIC interrupt
# placement and rates, softirq load, per-core CPU time, interrupt coalescing,
# idle states, and which threads run on which cores.
#
# WARNING: this collector slows down what it measures. Do NOT run it during measurement runs; use it
# only for separate diagnostic runs. Seen on duras (2026-12-05, back-to-back runs): with the collector
# ex.d p50 was 2.1 us and 27% of lh d21 was above 12.5 us; without it, 1.45 us and 2%.
#
# Usage: collect-sysinfo.sh outDir {durationSeconds {intervalSeconds}}
#   outDir           directory to write into (created if missing)
#   durationSeconds  stop after this long (default: run until SIGINT/SIGTERM)
#   intervalSeconds  sampling period (default: 60)
#
# For a diagnostic run, start it right after the experiment starts, e.g.
#   nohup bin/collect-sysinfo.sh ~/sysinfo-d1z 14400 60 > /dev/null 2>&1 &
# Run as root for the full picture (ethtool -c, cpupower, IRQ affinity, bpftrace of the
# media driver send syscalls: needs the daemons running; TRACE_SEND=0 disables, AERON_PID overrides the pid;
# bpftrace of NET_RX softirq timing and whether it runs inline or in ksoftirqd: TRACE_SOFTIRQ=0 disables).
# Sample timestamps are wall-clock, to line up with the log timestamps.
#############################################

OUT=$1
DURATION=${2:-0}
INTERVAL=${3:-60}

if [ -z "${OUT}" ] ; then
	echo "Usage: $0 outDir {durationSeconds {intervalSeconds}}" >&2
	exit 1
fi
mkdir -p "${OUT}/samples" || exit 1

# When run via sudo, give everything back to the invoking user so it can be removed without sudo.
fixperm() {
	if [ "$(id -u)" = "0" ] && [ -n "${SUDO_USER}" ] ; then
		chown -R "${SUDO_USER}:" "${OUT}" 2> /dev/null
	fi
}
fixperm
trap fixperm EXIT

have() { command -v "$1" > /dev/null 2>&1; }
# turbostat reads model-specific registers
[ "$(id -u)" = "0" ] && modprobe msr 2> /dev/null

# interfaces other than loopback, and the driver names behind them (used to find their IRQ lines)
IFACES=$(ls /sys/class/net | grep -v '^lo$')
IRQ_PATTERN=$(
	for i in ${IFACES} ; do
		echo "${i}"
		have ethtool && ethtool -i "${i}" 2> /dev/null | awk '/^driver:/ {print $2}'
	done | sort -u | paste -sd'|'
)

# ---- static information, taken once ------------------------------------------------------
{
	echo "# started $(date '+%F %T')  host=$(hostname)  kernel=$(uname -r)"
	echo "# interfaces: ${IFACES}"
	echo "# irq pattern: ${IRQ_PATTERN}"
	echo "# cpus: $(nproc)"
	echo "# cmdline: $(cat /proc/cmdline)"
	# CPU topology: which logical cpus are hyperthread siblings of each other (a busy sibling slows its partner)
	echo "# topology (CPU NODE SOCKET CORE caches; cpus with the same CORE are hyperthread siblings):"
	lscpu -e=CPU,NODE,SOCKET,CORE,CACHE 2> /dev/null | sed "s/^/#   /"
	echo "# thread_siblings_list: $(for c in /sys/devices/system/cpu/cpu[0-9]* ; do echo -n "$(basename $c)=$(cat $c/topology/thread_siblings_list 2> /dev/null) " ; done)"
} > "${OUT}/info.txt"

for i in ${IFACES} ; do
	{
		echo "===== ${i} ====="
		ip -br addr show "${i}"
		have ethtool && ethtool -i "${i}"
		have ethtool && ethtool -c "${i}"
		have ethtool && ethtool -g "${i}"
		have ethtool && ethtool -l "${i}"
	} >> "${OUT}/nic-settings.txt" 2>&1
done

{
	have cpupower && cpupower idle-info
	have cpupower && cpupower frequency-info
	echo "--- governor / idle states per cpu0"
	cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor 2> /dev/null
	for s in /sys/devices/system/cpu/cpu0/cpuidle/state* ; do
		[ -d "$s" ] && echo "$(basename $s) name=$(cat $s/name) disable=$(cat $s/disable) latency_us=$(cat $s/latency)"
	done
} > "${OUT}/cpu-idle.txt" 2>&1

snapshot_irq_affinity() {
	for irq in $(grep -E "${IRQ_PATTERN}" /proc/interrupts | cut -d: -f1 | tr -d ' ') ; do
		echo "irq ${irq} $(grep -E "^ *${irq}:" /proc/interrupts | awk '{print $NF}') affinity=$(cat /proc/irq/${irq}/smp_affinity_list 2> /dev/null) effective=$(cat /proc/irq/${irq}/effective_affinity_list 2> /dev/null)"
	done
}
snapshot_irq_affinity > "${OUT}/irq-affinity-start.txt"

# which NIC the kernel picks for multicast depends on routing, which can differ between boots
snapshot_net() {
	echo "--- $(date '+%F %T') ip route get 224.0.1.1"
	ip route get 224.0.1.1 2>&1
	echo "--- ip route"
	ip route 2>&1
	echo "--- ip maddr"
	ip maddr 2>&1
	echo "--- ip -s link"
	ip -s link 2>&1
}
snapshot_net > "${OUT}/net-start.txt"

# CPU frequency and temperatures: a boot-to-boot baseline shift shows up here
snapshot_cpu() {
	echo "--- $(date '+%F %T') current MHz per cpu"
	awk '/^processor/ {p=$3} /^cpu MHz/ {printf "cpu%s %s\n", p, $4}' /proc/cpuinfo
	echo "--- governor / scaling cur,min,max kHz per cpu"
	for c in /sys/devices/system/cpu/cpu[0-9]* ; do
		echo "$(basename $c) $(cat $c/cpufreq/scaling_governor 2> /dev/null) $(cat $c/cpufreq/scaling_cur_freq 2> /dev/null) $(cat $c/cpufreq/scaling_min_freq 2> /dev/null) $(cat $c/cpufreq/scaling_max_freq 2> /dev/null)"
	done
	have cpupower && { echo "--- cpupower frequency-info"; cpupower frequency-info 2>&1 | grep -E 'driver|governor|current|boost|Boost'; }
	echo "--- sensors"
	have sensors && sensors 2>&1 | grep -iE 'core|package|tctl|tdie|temp'
	for z in /sys/class/thermal/thermal_zone* ; do
		[ -d "$z" ] && echo "$(basename $z) $(cat $z/type 2> /dev/null) $(( $(cat $z/temp 2> /dev/null || echo 0) / 1000 ))C"
	done
	# a switch away from tsc (watchdog) makes every System.nanoTime() a slow call: steps all measurements at once
	echo "--- clocksource: $(cat /sys/devices/system/clocksource/clocksource0/current_clocksource 2> /dev/null)"
	# turbo / power-limit state: a sustained all-core spin load can be held at the base clock by the package power limit
	for p in intel_pstate/status intel_pstate/no_turbo intel_pstate/max_perf_pct intel_pstate/min_perf_pct ; do
		[ -r /sys/devices/system/cpu/$p ] && echo "--- $p: $(cat /sys/devices/system/cpu/$p)"
	done
	for r in /sys/class/powercap/intel-rapl:[0-9] ; do
		[ -d "$r" ] || continue
		echo "--- rapl $(basename $r) $(cat $r/name 2> /dev/null) energy_uj=$(cat $r/energy_uj 2> /dev/null)"
		for c in $r/constraint_[0-9]_name ; do
			n=${c%_name}
			echo "    $(cat $c) limit_uw=$(cat ${n}_power_limit_uw 2> /dev/null) window_us=$(cat ${n}_time_window_us 2> /dev/null)"
		done
	done
	echo "--- throttling counters (cumulative)"
	grep -H . /sys/devices/system/cpu/cpu[0-9]*/thermal_throttle/*_throttle_count 2> /dev/null
}
snapshot_cpu > "${OUT}/cpu-freq-start.txt" 2>&1

# ---- why the clock is held below the request: MSR_CORE_PERF_LIMIT_REASONS (0x64f) ----------------------
# Low 16 bits = reasons active right now, high 16 bits = sticky log since the last clear. Read on every CPU each
# sample; the log is cleared at start so the end value covers this run only (CLEAR_LIMITS=0 keeps it).
# Needs root and msr-tools (rdmsr/wrmsr); skipped otherwise. Decoded in summary.txt.
LIMITS=0
if [ "$(id -u)" = "0" ] && have rdmsr ; then
	LIMITS=1
fi
snapshot_limits() {
	[ ${LIMITS} -eq 1 ] || return
	# rdmsr -a prints either the bare value or "CPU n: value", depending on the msr-tools version
	rdmsr -a -0 0x64f 2>&1 | awk '{c = NR-1; if ($1 == "CPU") { c = $2; sub(/:/, "", c) } v = $NF; sub(/^0x/, "", v); printf "cpu%s 0x%s\n", c, v}'
}
decode_limits() {
	# $1 = hex value; prints the active and logged reasons
	local v=$(( $1 )) names=( [0]=PROCHOT [1]=Thermal [4]=ResidencyStateRegulation [5]=RunningAvgThermalLimit [6]=VRThermAlert [7]=VRThermDesignCurrent [8]=Other/electrical [10]=PL1 [11]=PL2 [12]=MaxTurboLimit [13]=TurboTransitionAttenuation )
	local act="" log="" b
	for b in "${!names[@]}" ; do
		(( (v >> b) & 1 )) && act="${act} ${names[$b]}"
		(( (v >> (b + 16)) & 1 )) && log="${log} ${names[$b]}"
	done
	echo "active:${act:- none}  |  logged during run:${log:- none}"
}
if [ ${LIMITS} -eq 1 ] ; then
	snapshot_limits > "${OUT}/limits-start.txt"
	if [ "${CLEAR_LIMITS:-1}" != "0" ] ; then
		wrmsr -a 0x64f 0 2>> "${OUT}/limits-start.txt" && echo "# log cleared $(date '+%F %T')" >> "${OUT}/limits-start.txt"
	fi
else
	echo "limit reasons skipped: needs root and msr-tools (sudo apt install msr-tools)" > "${OUT}/limits-start.txt"
fi

snapshot_threads() {
	# psr = core the thread last ran on; allowed = its taskset affinity
	for pid in $(pgrep -f 'net.a_cappella|aeron|java') ; do
		echo "== pid ${pid}: $(tr '\0' ' ' < /proc/${pid}/cmdline | cut -c1-120)"
		for t in /proc/${pid}/task/* ; do
			tid=$(basename $t)
			echo "$(cat $t/comm) tid=${tid} psr=$(awk '{print $39}' $t/stat 2> /dev/null) allowed=$(taskset -pc ${tid} 2> /dev/null | awk -F: '{print $2}' | tr -d ' ')"
		done
	done
}
snapshot_threads > "${OUT}/threads-start.txt" 2>&1

# ---- send syscall latency of the Aeron media driver (bpftrace) ----------------------------------
# Histogram, per thread, of the time spent inside sendto/sendmsg/sendmmsg, in 1 us buckets 0..40 (>40 in the
# last bucket). Tests whether a shared sender/receiver thread is delayed by its own send syscalls.
# Needs root and bpftrace; skipped otherwise. Disable with TRACE_SEND=0.
# The driver pid is read from daemons-aeron/var/daemons*.pid (written by its start.sh); override with AERON_PID.
BPF_PID=
SCRIPT_DIR=$(dirname "$(readlink -f "$0")")
find_driver_pid() {
	[ -n "${AERON_PID}" ] && { echo "${AERON_PID}"; return; }
	# deployed layout: /opt/madrigal/releases/daemons-aeron-<version>/var/daemons<instance>.pid
	for f in "${SCRIPT_DIR}"/../daemons-aeron/var/daemons*.pid /opt/madrigal/daemons-aeron/var/daemons*.pid /opt/madrigal/releases/daemons-aeron-*/var/daemons*.pid ; do
		if [ -f "$f" ] && [ -e "/proc/$(cat $f)" ] ; then cat "$f"; return; fi
	done
	# last resort: the java process started with user.dir in daemons-aeron
	pgrep -f 'java.*user.dir=[^ ]*daemons-aeron' | head -1
}
if [ "${TRACE_SEND:-1}" != "0" ] ; then
	DRV_PID=$(find_driver_pid)
	if [ "$(id -u)" != "0" ] ; then
		echo "send trace skipped: not root" > "${OUT}/sendto-hist.txt"
	elif ! have bpftrace ; then
		echo "send trace skipped: bpftrace not installed (sudo apt install bpftrace)" > "${OUT}/sendto-hist.txt"
	elif [ -z "${DRV_PID}" ] ; then
		echo "send trace skipped: media driver pid not found (start the daemons first, or set AERON_PID)" > "${OUT}/sendto-hist.txt"
	else
		echo "# driver pid ${DRV_PID}; histograms in us; sendto/sendmsg/sendmmsg duration per thread" > "${OUT}/sendto-hist.txt"
		bpftrace -e "
			tracepoint:syscalls:sys_enter_sendto, tracepoint:syscalls:sys_enter_sendmsg, tracepoint:syscalls:sys_enter_sendmmsg
			/pid == ${DRV_PID}/ { @start[tid] = nsecs; }
			tracepoint:syscalls:sys_exit_sendto, tracepoint:syscalls:sys_exit_sendmsg, tracepoint:syscalls:sys_exit_sendmmsg
			/@start[tid]/ { @send_us[comm] = lhist((nsecs - @start[tid]) / 1000, 0, 40, 1); @send_ns_max[comm] = max(nsecs - @start[tid]); delete(@start[tid]); }
			END { clear(@start); }" >> "${OUT}/sendto-hist.txt" 2>&1 &
		BPF_PID=$!
	fi
fi


# ---- NET_RX softirq timing (bpftrace) -------------------------------------------------------
# Per CPU: how long each NET_RX softirq runs, how long it waits between being raised and starting, and
# whether it ran inline (in the context that raised it, e.g. in sendto) or in the ksoftirqd thread.
# A deferral to ksoftirqd, or a long raise-to-entry wait, is a candidate for the slow hump of lh d32.
# Limitation: the raise is matched to the entry on the same CPU (true for the local loopback delivery).
# Needs root and bpftrace; disable with TRACE_SOFTIRQ=0. Output: softirq-hist.txt (script: softirq.bt).
BPF_PID2=
if [ "${TRACE_SOFTIRQ:-1}" != "0" ] ; then
	if [ "$(id -u)" != "0" ] ; then
		echo "softirq trace skipped: not root" > "${OUT}/softirq-hist.txt"
	elif ! have bpftrace ; then
		echo "softirq trace skipped: bpftrace not installed (sudo apt install bpftrace)" > "${OUT}/softirq-hist.txt"
	else
		cat > "${OUT}/softirq.bt" <<'BT'
// vec 3 = NET_RX; one histogram bucket per microsecond, 0..40 (>40 in the last bucket)
tracepoint:irq:softirq_raise /args.vec == 3/
{
	if (@raise[cpu] == 0) { @raise[cpu] = nsecs; }
}
tracepoint:irq:softirq_entry /args.vec == 3/
{
	@entry[cpu] = nsecs;
	if (strncmp(comm, "ksoftirqd", 9) == 0) { @net_rx_in_ksoftirqd[cpu] = count(); } else { @net_rx_inline[cpu] = count(); }
	if (@raise[cpu] != 0) {
		@raise_to_entry_us[cpu] = lhist((nsecs - @raise[cpu]) / 1000, 0, 40, 1);
		@raise[cpu] = 0;
	}
}
tracepoint:irq:softirq_exit /args.vec == 3 && @entry[cpu] != 0/
{
	@net_rx_run_us[cpu] = lhist((nsecs - @entry[cpu]) / 1000, 0, 40, 1);
	@net_rx_run_max_ns[cpu] = max(nsecs - @entry[cpu]);
	@entry[cpu] = 0;
}
END { clear(@raise); clear(@entry); }
BT
		echo "# NET_RX softirq: per cpu; see ${OUT}/softirq.bt for the definitions" > "${OUT}/softirq-hist.txt"
		bpftrace "${OUT}/softirq.bt" >> "${OUT}/softirq-hist.txt" 2>&1 &
		BPF_PID2=$!
	fi
fi

# ksoftirqd threads: cpu time and context switches, one line per thread; deltas go into the summary
snapshot_ksoftirqd() {
	for pid in $(pgrep ksoftirqd) ; do
		[ -r /proc/${pid}/stat ] || continue
		echo "$(cat /proc/${pid}/comm) pid=${pid} utime=$(awk '{print $14}' /proc/${pid}/stat) stime=$(awk '{print $15}' /proc/${pid}/stat) vol=$(awk '/^voluntary_ctxt_switches/ {print $2}' /proc/${pid}/status) nonvol=$(awk '/^nonvoluntary_ctxt_switches/ {print $2}' /proc/${pid}/status)"
	done
}

# ---- periodic samples ---------------------------------------------------------------------
STOP=0
trap 'STOP=1' INT TERM

T0=$(date +%s)
N=0
while [ ${STOP} -eq 0 ] ; do
	TS=$(date +%Y%m%d_%H%M%S)
	N=$((N+1))
	S="${OUT}/samples/${TS}"
	cp /proc/interrupts "${S}.interrupts"
	cp /proc/softirqs   "${S}.softirqs"
	cp /proc/stat       "${S}.stat"
	# busiest threads right now (second top frame = rate over the 1s interval, not since start)
	top -H -b -n2 -d1 -w 200 2> /dev/null | awk '/^top -/ {buf=""} {buf=buf $0 "\n"} END {printf "%s", buf}' | head -40 > "${S}.top"
	[ $((N % 10)) -eq 1 ] && snapshot_threads > "${S}.threads" 2>&1
	# frequency and temperature every sample (cheap); lets us see drift or throttling during the run
	snapshot_cpu > "${S}.cpu" 2>&1
	snapshot_ksoftirqd > "${S}.ksoftirqd" 2>&1
	snapshot_limits > "${S}.limits" 2>&1
	# measured (not requested) frequency per cpu, package power and temperature; needs root, turbostat and the msr module
	if [ "$(id -u)" = "0" ] && have turbostat ; then
		turbostat --quiet --interval 1 --num_iterations 1 --show CPU,Avg_MHz,Busy%,Bzy_MHz,TSC_MHz,SMI,CoreTmp,PkgTmp,PkgWatt > "${S}.turbostat" 2>&1
	fi
	# keep ownership current, so even a killed (-9) run leaves removable files
	[ "$(id -u)" = "0" ] && [ -n "${SUDO_USER}" ] && chown "${SUDO_USER}:" "${S}".* 2> /dev/null

	if [ ${DURATION} -gt 0 ] && [ $(( $(date +%s) - T0 )) -ge ${DURATION} ] ; then
		break
	fi
	# sleep in short slices so a signal ends the loop promptly
	for ((k=0; k<INTERVAL && STOP==0; k++)) ; do sleep 1 ; done
done

# SIGINT makes bpftrace print its histograms; wait for them to finish writing
if [ -n "${BPF_PID2}" ] ; then
	kill -INT "${BPF_PID2}" 2> /dev/null
	wait "${BPF_PID2}" 2> /dev/null
fi
if [ -n "${BPF_PID}" ] ; then
	kill -INT "${BPF_PID}" 2> /dev/null
	wait "${BPF_PID}" 2> /dev/null
fi

# kernel messages during the run: clocksource/tsc watchdog, thermal throttling, MCE, hardware errors
if have journalctl ; then
	journalctl -k --since "@${T0}" --no-pager > "${OUT}/kernel-log.txt" 2>&1
else
	dmesg -T > "${OUT}/kernel-log.txt" 2>&1
fi

snapshot_irq_affinity > "${OUT}/irq-affinity-end.txt"
snapshot_net > "${OUT}/net-end.txt"
snapshot_cpu > "${OUT}/cpu-freq-end.txt" 2>&1
snapshot_limits > "${OUT}/limits-end.txt" 2>&1
snapshot_threads > "${OUT}/threads-end.txt" 2>&1

# ---- summary: first vs last sample ----------------------------------------------------------
FIRST=$(ls "${OUT}/samples"/*.interrupts | head -1)
LAST=$(ls "${OUT}/samples"/*.interrupts | tail -1)
SECS=$(( $(date -d "$(basename ${LAST} .interrupts | sed 's/_/ /;s/\(....\)\(..\)\(..\) \(..\)\(..\)\(..\)/\1-\2-\3 \4:\5:\6/')" +%s) - $(date -d "$(basename ${FIRST} .interrupts | sed 's/_/ /;s/\(....\)\(..\)\(..\) \(..\)\(..\)\(..\)/\1-\2-\3 \4:\5:\6/')" +%s) ))
{
	echo "window: $(basename ${FIRST} .interrupts) .. $(basename ${LAST} .interrupts)  (${SECS}s, ${N} samples)"
	echo
	echo "multicast route (start): $(grep -A1 'ip route get' "${OUT}/net-start.txt" | tail -1)"
	echo "multicast route (end):   $(grep -A1 'ip route get' "${OUT}/net-end.txt" | tail -1)"
	echo
	echo "bytes/packets per interface during the window (from ip -s link, rx then tx):"
	for f in net-start net-end ; do
		awk -v tag="${f}" '/^[0-9]+: / {gsub(":","",$2); ifc=$2} /RX:/ {getline; rx=$1" "$2} /TX:/ {getline; print tag, ifc, "rx=" rx, "tx=" $1" "$2}' "${OUT}/${f}.txt"
	done | sort -k2,2 -k1,1
	echo "(the two lines per interface are start then end; subtract to get the window's traffic)"
	echo
	echo "CPU MHz per core, first vs last sample (cpu-freq-start/end.txt; per-sample in samples/*.cpu):"
	for f in cpu-freq-start cpu-freq-end ; do
		echo "${f}: $(awk '/^--- .*current MHz/ {on=1; next} /^---/ {on=0} on {printf "%s=%d ", $1, $2}' "${OUT}/${f}.txt")"
	done
	echo "hottest temperature in first/last sample:"
	for f in cpu-freq-start cpu-freq-end ; do
		echo "${f}: $(grep -oE '[0-9]+(\.[0-9]+)?(Â°C|C)' "${OUT}/${f}.txt" | sort -n | tail -1)"
	done
	echo
	echo "NIC interrupts per CPU during the window (cpu:count, nonzero only):"
	awk -v pat="${IRQ_PATTERN}" 'NR==FNR { for(i=2;i<=NF;i++) b[$1,i]=$i; next }
		$0 ~ pat { line=$1; for(i=2;i<=NF;i++) if ($i ~ /^[0-9]+$/ && $i-b[$1,i]>0) line=line " cpu" (i-2) ":" ($i-b[$1,i]); print line " " $NF }' \
		"${FIRST}" "${LAST}"
	echo
	echo "NET_RX / NET_TX softirqs per CPU during the window:"
	for k in NET_RX NET_TX ; do
		awk -v k="${k}:" 'NR==FNR { if ($1==k) for(i=2;i<=NF;i++) b[i]=$i; next }
			$1==k { line=k; for(i=2;i<=NF;i++) if ($i-b[i]>0) line=line " cpu" (i-2) ":" ($i-b[i]); print line }' \
			"${FIRST%.interrupts}.softirqs" "${LAST%.interrupts}.softirqs"
	done
	echo
	echo "ksoftirqd threads during the window (cpu time in clock ticks, context switches; nonzero only):"
	awk 'function val(s) { sub(/^[a-z]+=/, "", s); return s+0 }
		NR==FNR { b[$1]=val($3)+val($4); bv[$1]=val($5)+val($6); next }
		{ dt=val($3)+val($4)-b[$1]; dc=val($5)+val($6)-bv[$1]; if (dt>0 || dc>0) printf "%s ticks=%d ctxsw=%d\n", $1, dt, dc }' \
		"${FIRST%.interrupts}.ksoftirqd" "${LAST%.interrupts}.ksoftirqd"
	echo "(no lines above = ksoftirqd never ran: all softirq work was done inline)"
	echo
	echo "NET_RX softirq trace (softirq-hist.txt): runs inline vs in ksoftirqd, per cpu, and the slowest run in ns:"
	grep -E '^@net_rx_(inline|in_ksoftirqd|run_max_ns)\[' "${OUT}/softirq-hist.txt" 2> /dev/null || head -1 "${OUT}/softirq-hist.txt" 2> /dev/null
	echo
	echo "Clock limit reasons (MSR 0x64f), end of run, per distinct value over the CPUs:"
	if [ ${LIMITS} -eq 1 ] && [ -s "${OUT}/limits-end.txt" ] ; then
		awk '{print $2}' "${OUT}/limits-end.txt" | sort | uniq -c | while read n v ; do
			echo "  ${n} cpu(s) ${v}: $(decode_limits ${v})"
		done
		echo "  first sample in which each logged reason appears (cpu3):"
		seen=0
		for s in "${OUT}/samples"/*.limits ; do
			[ -e "${s}" ] || continue
			v=$(awk '$1=="cpu3" {print $2}' "${s}")
			[ -n "${v}" ] || continue
			hi=$(( (v >> 16) & 0xffff ))
			new=$(( hi & ~seen ))
			if [ ${new} -ne 0 ] ; then
				echo "    $(basename ${s} .limits): $(decode_limits $(( new << 16 )) | sed 's/.*logged during run://')"
				seen=$(( seen | hi ))
			fi
		done
	else
		head -1 "${OUT}/limits-start.txt" 2> /dev/null
	fi
	echo
	echo "turbostat, first and last sample (Bzy_MHz = measured clock while busy; PkgWatt/PkgTmp = package power and temperature):"
	for t in "$(ls "${OUT}/samples"/*.turbostat 2> /dev/null | head -1)" "$(ls "${OUT}/samples"/*.turbostat 2> /dev/null | tail -1)" ; do
		[ -n "${t}" ] && { echo "-- $(basename ${t})"; cat "${t}"; }
	done
	echo
	echo "CPU time per core during the window (percent; busy = everything but idle/iowait):"
	awk 'NR==FNR { if ($1 ~ /^cpu[0-9]/) for(i=2;i<=9;i++) b[$1,i]=$i; next }
		$1 ~ /^cpu[0-9]/ { tot=0; for(i=2;i<=9;i++) tot+=$i-b[$1,i];
			if (tot>0) printf "%s busy=%5.1f%% soft=%5.1f%% irq=%5.1f%% sys=%5.1f%% user=%5.1f%%\n", $1,
				100*(tot-($5-b[$1,5])-($6-b[$1,6]))/tot, 100*($8-b[$1,8])/tot, 100*($7-b[$1,7])/tot, 100*($4-b[$1,4])/tot, 100*($2-b[$1,2]+$3-b[$1,3])/tot }' \
		"${FIRST%.interrupts}.stat" "${LAST%.interrupts}.stat"
} > "${OUT}/summary.txt" 2>&1

echo "Done: ${OUT}/summary.txt"
