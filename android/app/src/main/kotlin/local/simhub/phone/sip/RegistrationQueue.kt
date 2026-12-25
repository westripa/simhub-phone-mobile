package local.simhub.phone.sip

/** Main-looper only. A SIP transport can serve more than one displayed line. */
internal class RegistrationQueue(
    private val post: (Long, () -> Unit) -> Unit,
    private val send: (List<String>) -> Unit,
) {
    private val pending = linkedSetOf<String>()
    private var scheduled = false
    private val delays = longArrayOf(2_000, 5_000, 10_000, 20_000, 30_000)
    private class Retry(val attempt: Int, var waiting: Boolean = true)
    private val retries = mutableMapOf<String, Retry>()

    fun enqueue(keys: List<String>) {
        for (key in keys) {
            if (retries[key]?.waiting != true) pending.add(key)
        }
        if (scheduled || pending.isEmpty()) return
        scheduled = true
        post(0, ::drain)
    }

    private fun drain() {
        val batch = pending.take(4)
        batch.forEach(pending::remove)
        if (batch.isNotEmpty()) send(batch)
        if (pending.isEmpty()) scheduled = false else post(60, ::drain)
    }

    fun retry(key: String) {
        val previous = retries[key]
        if (previous?.waiting == true) return
        pending.remove(key)
        val retry = Retry(minOf((previous?.attempt ?: -1) + 1, delays.lastIndex))
        retries[key] = retry
        val base = delays[retry.attempt]
        post(base + kotlin.random.Random.nextLong(base / 5)) {
            if (retries[key] === retry) {
                retry.waiting = false
                enqueue(listOf(key))
            }
        }
    }

    fun cancel(key: String): Boolean {
        pending.remove(key)
        return retries.remove(key) != null
    }

    fun clear() {
        pending.clear()
        retries.clear()
    }
}
