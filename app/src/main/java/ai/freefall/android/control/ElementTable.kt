package ai.freefall.android.control

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.roundToInt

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

    fun toPromptLines(mapping: Mapping, norm1000: Boolean = false): List<String> = entries.values.map { e ->
        val maxX = (mapping.display.widthPx - 1).coerceAtLeast(0).toDouble()
        val maxY = (mapping.display.heightPx - 1).coerceAtLeast(0).toDouble()
        val topLeft = mapping.toShot(
            e.bounds.left.toDouble().coerceIn(0.0, maxX),
            e.bounds.top.toDouble().coerceIn(0.0, maxY)
        )
        val botRight = mapping.toShot(
            (e.bounds.right - 1).toDouble().coerceIn(0.0, maxX),
            (e.bounds.bottom - 1).toDouble().coerceIn(0.0, maxY)
        )
        val rectStr = if (topLeft != null && botRight != null) {
            val x = topLeft.first
            val y = topLeft.second
            val w = (botRight.first - topLeft.first + 1).coerceAtLeast(1)
            val h = (botRight.second - topLeft.second + 1).coerceAtLeast(1)
            if (norm1000) {
                val nx = (x * 1000.0 / mapping.shotW.coerceAtLeast(1)).roundToInt()
                val ny = (y * 1000.0 / mapping.shotH.coerceAtLeast(1)).roundToInt()
                val nw = (w * 1000.0 / mapping.shotW.coerceAtLeast(1)).roundToInt()
                val nh = (h * 1000.0 / mapping.shotH.coerceAtLeast(1)).roundToInt()
                "[$nx,$ny,$nw,$nh]"
            } else {
                "[$x,$y,$w,$h]"
            }
        } else "[0,0,0,0]"
        "#${e.id} ${e.role} \"${e.label.take(60)}\" $rectStr${if (!e.enabled) " (disabled)" else ""}"
    }

    companion object {
        private const val MAX_ELEMENTS = 150

        fun build(root: AccessibilityNodeInfo?): ElementTable {
            return buildFromRoots(listOfNotNull(root))
        }

        fun buildFromRoots(roots: List<AccessibilityNodeInfo>): ElementTable {
            if (roots.isEmpty()) return ElementTable(emptyMap())
            val map = linkedMapOf<Int, ElementSnapshot>()
            var nextId = 1

            fun collectDescendantText(node: AccessibilityNodeInfo, depth: Int = 0): String {
                if (depth > 3) return ""
                val own = (node.text ?: node.contentDescription ?: node.hintText ?: "").toString().trim()
                if (own.isNotEmpty() && !node.isPassword) return own
                val parts = mutableListOf<String>()
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    val t = collectDescendantText(child, depth + 1)
                    if (t.isNotEmpty()) parts.add(t)
                    if (parts.size >= 2) break
                }
                return parts.joinToString(" ").trim()
            }

            fun walk(node: AccessibilityNodeInfo) {
                if (map.size >= MAX_ELEMENTS) return
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val visible = node.isVisibleToUser && !bounds.isEmpty
                val actionable = node.isClickable || node.isEditable || node.isFocusable || node.isCheckable
                val directLabel = (node.text ?: node.contentDescription ?: node.hintText ?: "").toString().trim()
                val label = if (directLabel.isNotEmpty() || !actionable) {
                    directLabel
                } else {
                    collectDescendantText(node)
                }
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

            for (root in roots) {
                walk(root)
                if (map.size >= MAX_ELEMENTS) break
            }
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
