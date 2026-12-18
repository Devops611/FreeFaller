package ai.freefall.android.storage

data class TrajectoryMemory(
    val id: Long = 0L,
    val task: String,
    val packageName: String,
    val summary: String,
    val steps: List<String>,
    val timestampMs: Long
)

/**
 * Local trajectory & app-quirk memory interface for recalling how past tasks succeeded.
 */
interface MemoryStore {
    fun recordTrajectory(task: String, packageName: String, summary: String, steps: List<String>)
    fun recallRelevant(query: String, packageName: String = "", limit: Int = 3): List<TrajectoryMemory>
    fun count(): Int
    fun clear()
}

class InMemoryMemoryStore(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : MemoryStore {
    private val items = mutableListOf<TrajectoryMemory>()
    private var nextId = 1L

    override fun recordTrajectory(task: String, packageName: String, summary: String, steps: List<String>) {
        if (task.isBlank() || steps.isEmpty()) return
        synchronized(items) {
            items.add(
                TrajectoryMemory(
                    id = nextId++,
                    task = task.trim(),
                    packageName = packageName.trim(),
                    summary = summary.trim(),
                    steps = steps.take(12),
                    timestampMs = clockMs()
                )
            )
        }
    }

    override fun recallRelevant(query: String, packageName: String, limit: Int): List<TrajectoryMemory> {
        val tokens = query.lowercase().split(Regex("""\W+""")).filter { it.length >= 2 }.toSet()
        val pkg = packageName.trim().lowercase()
        return synchronized(items) {
            items.asSequence()
                .map { item ->
                    val hay = "${item.task} ${item.summary} ${item.packageName}".lowercase()
                    var score = tokens.count { it in hay } * 2
                    if (pkg.isNotEmpty() && item.packageName.lowercase() == pkg) score += 3
                    item to score
                }
                .filter { (_, score) -> score > 0 }
                .sortedWith(compareByDescending<Pair<TrajectoryMemory, Int>> { it.second }.thenByDescending { it.first.timestampMs })
                .take(limit)
                .map { it.first }
                .toList()
        }
    }

    override fun count(): Int = synchronized(items) { items.size }

    override fun clear() {
        synchronized(items) { items.clear() }
    }
}
