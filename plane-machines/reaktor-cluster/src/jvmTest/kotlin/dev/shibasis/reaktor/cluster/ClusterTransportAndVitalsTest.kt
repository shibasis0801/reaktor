package dev.shibasis.reaktor.cluster

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ClusterTransportAndVitalsTest {
    private val baseOutput = """
        hw.ncpu: 10
        hw.memsize: 34359738368
        kern.memorystatus_vm_pressure_level: 1
        vm.swapusage: total = 2048.00M used = 256.00M free = 1792.00M
        vm.loadavg: { 1.42 1.88 2.15 }
        Mach Virtual Memory Statistics: (page size of 16384 bytes)
        Pages occupied by compressor: 2048.
        System-wide memory free percentage: 72%
        CPU usage: 12.0% user, 4.0% sys, 84.0% idle
        Filesystem 1024-blocks Used Available Capacity Mounted on
        /dev/disk3s5 500000000 200000000 300000000 40% /System/Volumes/Data

        REAKTOR_VITALS
        chip=Apple M1 Pro
        os_version=macOS 15.5
        uptime_seconds=172800
        net_addr=192.168.0.13
        net_iface=en0
        thermal_state=Nominal
        gpu_util_pct=18
        power_watts=19.45
        battery_pct=95
        battery_state=Discharging
        battery_health_pct=89
        battery_cycles=142
        battery_temp_c=31.4
        cpu_temp_c=46.8
        soc_peak_temp_c=49.5
        nand_temp_c=38.2
        sensor=PMU tdie8|49.5
        sensor=PMU tdie1|46.8
        sensor=NAND CH0 temp|38.2

        REAKTOR_ROLES

        REAKTOR_PROCESSES
        100 10.0 1024 /usr/bin/java
    """.trimIndent()

    @BeforeTest fun resetBefore() { ClusterTransport.clearCache() }
    @AfterTest fun resetAfter() { ClusterTransport.clearCache() }

    @Test fun hostProbeParsesTemperaturesPowerBatteryGpuUptimeAndNetworkVitals() {
        val host = HostProbe.parse("worker", "worker", listOf("build", "device"), baseOutput, 1_800_000_000_000L)
        assertEquals("Live", host.truth)
        val vitals = assertNotNull(host.vitals)
        assertEquals("Apple M1 Pro", vitals.chip)
        assertEquals("macOS 15.5", vitals.osVersion)
        assertEquals(172_800L, vitals.uptimeSeconds)
        assertEquals(1.42, vitals.loadAvg1)
        assertEquals(1.88, vitals.loadAvg5)
        assertEquals(2.15, vitals.loadAvg15)
        assertEquals(46.8, vitals.cpuTempC)
        assertEquals(49.5, vitals.socPeakTempC)
        assertEquals(38.2, vitals.nandTempC)
        assertEquals(31.4, vitals.batteryTempC)
        assertEquals("Nominal", vitals.thermalState)
        assertEquals(18.0, vitals.gpuUtilizationPercent)
        assertEquals(19.45, vitals.systemPowerWatts)
        assertEquals(95, vitals.batteryPercent)
        assertEquals("Discharging", vitals.batteryState)
        assertEquals(89, vitals.batteryHealthPercent)
        assertEquals(142, vitals.batteryCycles)
        assertEquals(500_000_000L * 1024L, vitals.diskTotalBytes)
        assertEquals(3, vitals.sensors.size)
        assertEquals("PMU tdie8", vitals.sensors.first().name)
        assertEquals("en0", host.transport?.interfaceName)
        assertEquals("192.168.0.13", host.transport?.address)
    }

    @Test fun workerDegradesFromThunderboltToLanWifiAndPromotesBackWhenThunderboltReturns() {
        val clock = AtomicLong(1_000_000L)
        var thunderboltUp = false
        val endpoints = listOf(
            TransportEndpoint("worker-tb", "Thunderbolt", priority = 1, timeoutSeconds = 2),
            TransportEndpoint("worker-lan", "LAN / Wi-Fi", priority = 2, timeoutSeconds = 3),
        )
        val calls = mutableListOf<String>()
        val probe = HostProbe(
            commands = ClusterCommands { command, _ ->
                val target = command[command.indexOf("--") + 1]
                calls += target
                if (target == "worker-tb" && !thunderboltUp) CommandResult(255, "No route to host")
                else CommandResult(0, baseOutput)
            },
            now = clock::get,
            fastTcpCheck = false,
        )

        // 1. Thunderbolt unplugged -> degrades cleanly to LAN / Wi-Fi
        val degraded = probe.read("worker-tb", endpoints)
        assertEquals("Reachable", degraded.state)
        assertEquals("worker-tb", degraded.id)
        assertEquals("LAN / Wi-Fi", degraded.transport?.kind)
        assertEquals("worker-lan", degraded.transport?.sshTarget)
        assertEquals("worker-tb", degraded.transport?.configuredTarget)
        assertTrue(degraded.transport?.degraded == true)
        assertTrue(degraded.transport?.fallbackReason.orEmpty().contains("LAN / Wi-Fi"))
        assertEquals(listOf("worker-tb", "worker-lan"), calls)

        // 2. Within the reprobe window (5s later), goes straight to active LAN / Wi-Fi without stalling on TB
        calls.clear()
        clock.addAndGet(5_000L)
        val cachedFallback = probe.read("worker-tb", endpoints)
        assertEquals("LAN / Wi-Fi", cachedFallback.transport?.kind)
        assertTrue(cachedFallback.transport?.degraded == true)
        assertEquals(listOf("worker-lan"), calls)

        // 3. Thunderbolt cable reconnected + reprobe window elapsed (15s later) -> promotes back to Thunderbolt!
        calls.clear()
        thunderboltUp = true
        clock.addAndGet(15_000L)
        val restored = probe.read("worker-tb", endpoints)
        assertEquals("Thunderbolt", restored.transport?.kind)
        assertEquals("worker-tb", restored.transport?.sshTarget)
        assertFalse(restored.transport?.degraded == true)
        assertEquals(listOf("worker-tb"), calls)
    }

    @Test fun terminalAndEndpointsResolveConfiguredTransports() {
        val root = Files.createTempDirectory("cluster-transport-")
        try {
            val cfgText = """
                {
                  "host": "worker-tb",
                  "host_transports": [
                    {"ssh": "worker-tb", "kind": "Thunderbolt", "priority": 1, "timeout_seconds": 2},
                    {"ssh": "worker-lan", "kind": "LAN / Wi-Fi", "priority": 2, "timeout_seconds": 3}
                  ]
                }
            """.trimIndent()
            Files.writeString(root.resolve("config.json"), cfgText)
            val parsed = Json.parseToJsonElement(cfgText).jsonObject
            val endpoints = ClusterTransport.endpoints(parsed, "worker-tb", sshConfig = null)
            assertEquals(listOf("worker-tb", "worker-lan"), endpoints.map { it.ssh })
            assertEquals(listOf("Thunderbolt", "LAN / Wi-Fi"), endpoints.map { it.kind })

            val terminal = ClusterTerminal(
                state = root,
                commands = ClusterCommands { command, _ ->
                    val target = command[command.indexOf("--") + 1]
                    if (target == "worker-tb") CommandResult(255, "unreachable") else CommandResult(0, "")
                },
            )
            assertEquals(listOf("ssh", "-tt", "--", "worker-lan"), terminal.command("worker-tb"))
        } finally {
            assertTrue(root.toFile().deleteTreeSafely(within = root.parent.toFile()))
        }
    }
}
