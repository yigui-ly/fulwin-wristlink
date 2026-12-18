package io.github.yigui.fulwin.digitalkey

/** One queue for both CCCD and characteristic writes. Access only from the relay handler. */
internal class RelayWrites {
    class Job(val target: Any, val label: String, val bytes: ByteArray, val onSuccess: (() -> Unit)? = null)
    private val waiting = ArrayDeque<Job>()
    var active: Job? = null
        private set

    fun enqueue(job: Job) { waiting.addLast(job) }

    fun startNext(): Job? {
        if (active != null) return null
        return waiting.removeFirstOrNull()?.also { active = it }
    }

    fun acknowledge(target: Any, success: Boolean): Job? {
        val job = active ?: return null
        if (job.target !== target) return null
        active = null
        if (success) job.onSuccess?.invoke() else waiting.clear()
        return job
    }

    fun clear() {
        waiting.clear()
        active = null
    }
}
