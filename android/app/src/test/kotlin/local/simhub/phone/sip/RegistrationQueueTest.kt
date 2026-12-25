package local.simhub.phone.sip

// Standalone JVM regression. Simulate consecutive keepalive tasks on the main looper.
fun main() {
    val tasks = ArrayDeque<() -> Unit>()
    val batches = mutableListOf<List<String>>()
    val queue = RegistrationQueue({ _, task -> tasks.addLast(task) }) { batches.add(it) }
    fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst()() }

    queue.enqueue(listOf("lost", "shared", "c", "d", "e"))
    queue.enqueue(listOf("renew", "shared"))
    drain()
    check(batches.flatten() == listOf("lost", "shared", "c", "d", "e", "renew")) {
        "A renewal displaced pending registrations or duplicated the shared transport: $batches"
    }
    check(batches.all { it.size <= 4 })
    println("PASS concurrent recovery and renewal preserve every transport exactly once")

    batches.clear()
    queue.retry("a")
    queue.retry("a")
    queue.retry("b")
    queue.enqueue(listOf("a", "b", "ready"))
    queue.cancel("b")
    drain()
    check(batches.flatten() == listOf("ready", "a")) { "Stale retry or skipped transport: $batches" }

    queue.retry("a")
    queue.enqueue(listOf("old"))
    queue.clear()
    queue.enqueue(listOf("new"))
    drain()
    check(batches.flatten() == listOf("ready", "a", "new")) { "A task survived network loss" }
    println("PASS independent retries and cancellation on account or network changes")
}
