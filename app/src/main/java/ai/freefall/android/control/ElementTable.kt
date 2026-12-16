package ai.freefall.android.control

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

data class ElementSnapshot(
    val id: Int,
    val role: String,
    val label: String,
    val bounds: Rect,
    val enabled: Boolean,
    val isPassword: Boolean,
    val packageName: String,
    val node: AccessibilityNodeInfo
)

/**
 * Builds the numbered `#N` element table from `AccessibilityNodeInfo` (`Elements.swift`)
 * and re-verifies snapshots before acting (`stale_target`).
 */
class ElementTable(
    private val entries: Map<Int, ElementSnapshot>
) {
    val ids: Set<Int> get() = entries.keys

    fun get(id: Int): ElementSnapshot? = entries[id]

    fun toPromptLines(mapping: Mapping): List<String> = entries.values.map { e ->
        val topLeft = mapping.toShot(e.bounds.left.toDouble(), e.bounds.top.toDouble())
        val botRight = mapping.toShot(e.bounds.right.toDouble(), e.bounds.bottom.toDouble())
        val rectStr = if (topLeft != null && botRight != null) {
            "[${topLeft.first},${topLeft.second},${botRight.first - topLeft.first},${botRight.second - topLeft.second}]"
        } else "[0,0,0,0]"
        "#${e.id} ${e.role} \"${e.label.take(60)}\" $rectStr${if (!e.enabled) " (disabled)" else ""}"
    }

    companion object {
        private const val MAX_ELEMENTS = 150

        fun build(root: AccessibilityNodeInfo?): ElementTable {
            if (root == null) return ElementTable(emptyMap())
            val map = linkedMapOf<Int, ElementSnapshot>()
            var nextId = 1

            fun walk(node: AccessibilityNodeInfo) {
                if (map.size >= MAX_ELEMENTS) return
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val visible = node.isVisibleToUser && !bounds.isEmpty
                val actionable = node.isClickable || node.isEditable || node.isFocusable || node.isCheckable
                val label = (node.text ?: node.contentDescription ?: node.hintText ?: "").toString().trim()
                if (visible && (actionable || label.isNotEmpty())) {
                    val role = node.className?.toString()?.substringAfterLast('.') ?: "View"
                    val pkg = node.packageName?.toString().orEmpty()
                    map[nextId] = ElementSnapshot(
                        id = nextId,
                        role = role,
                        label = if (node.isPassword) "[password]" else label,
                        bounds = bounds,
                        enabled = node.isEnabled,
                        isPassword = node.isPassword,
                        packageName = pkg,
                        node = node
                    )
                    nextId++
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { walk(it) }
                }
            }

            walk(root)
            return ElementTable(map)
        }

        fun isStale(expected: ElementSnapshot): Boolean {
            if (!expected.node.refresh()) return true
            val nowBounds = Rect()
            expected.node.getBoundsInScreen(nowBounds)
            val nowRole = expected.node.className?.toString()?.substringAfterLast('.') ?: "View"
            return nowRole != expected.role || nowBounds != expected.bounds
        }
    }
}
