package com.obot.app.agent

/** Global hard stop: cancels in-flight requests and releases HID keys within one second. */
internal class HardStopController(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    @Volatile
    private var stopped = false
    private val cancellables = ArrayList<() -> Unit>()

    fun register(cancel: () -> Unit) {
        val cancelImmediately = synchronized(lock) {
            if (stopped) {
                true
            } else {
                cancellables.add(cancel)
                false
            }
        }
        if (cancelImmediately) {
            runCatching { cancel() }
        }
    }

    fun unregister(cancel: () -> Unit) {
        synchronized(lock) {
            cancellables.remove(cancel)
        }
    }

    fun isStopped(): Boolean = stopped

    internal fun registeredCount(): Int = synchronized(lock) { cancellables.size }

    /** Returns elapsed milliseconds; callers assert it stays below the one-second budget. */
    fun trigger(): Long {
        val started = nowMs()
        val toCancel = synchronized(lock) {
            stopped = true
            val snapshot = cancellables.toList()
            cancellables.clear()
            snapshot
        }
        toCancel.forEach { cancel ->
            runCatching { cancel() }
        }
        return nowMs() - started
    }

    fun reset() {
        synchronized(lock) {
            cancellables.clear()
            stopped = false
        }
    }
}

/** Global integration point for voice / notification / UI hard stop entry points. */
internal object AgentStopHub {
    private val controller = HardStopController()
    @Volatile
    private var hid: HidControl = NoOpHidControl
    @Volatile
    private var onStopListener: (() -> Unit)? = null

    fun controller(): HardStopController = controller

    fun installHid(control: HidControl) {
        hid = control
    }

    fun installStopListener(listener: (() -> Unit)?) {
        onStopListener = listener
    }

    fun isDefaultHid(): Boolean = hid === NoOpHidControl

    fun triggerStopOnly(): Long {
        val elapsed = controller.trigger()
        runCatching { onStopListener?.invoke() }
        return elapsed
    }

    fun releaseHidOnly() {
        hid.releaseAll()
    }

    fun hardStop(): Long {
        val elapsed = triggerStopOnly()
        releaseHidOnly()
        return elapsed
    }
}

/** Integration seam: t036 owns the real HID channel; this task defines the release contract. */
internal interface HidControl {
    fun releaseAll()
}

internal object NoOpHidControl : HidControl {
    override fun releaseAll() = Unit
}
