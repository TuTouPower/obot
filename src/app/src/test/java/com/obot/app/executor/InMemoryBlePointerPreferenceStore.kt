package com.obot.app.executor

/** 仅供单测使用的内存态蓝牙指针策略与探测结果存储。 */
class InMemoryBlePointerPreferenceStore(
    private var policy: BlePointerPolicy = BlePointerPolicy.AUTO,
) : BlePointerPreferenceStore {
    private val probes = mutableMapOf<String, BleAbsProbeOutcome>()

    override fun loadPolicy(): BlePointerPolicy = policy

    override fun savePolicy(policy: BlePointerPolicy) {
        this.policy = policy
    }

    override fun loadDeviceProbe(deviceKey: String): BleAbsProbeOutcome =
        probes[deviceKey] ?: BleAbsProbeOutcome.UNKNOWN

    override fun saveDeviceProbe(deviceKey: String, outcome: BleAbsProbeOutcome) {
        probes[deviceKey] = outcome
    }

    override fun clearDeviceProbe(deviceKey: String) {
        probes.remove(deviceKey)
    }

    override fun clearAllDeviceProbes() {
        probes.clear()
    }
}
