package ai.freefall.android.control

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import ai.freefall.android.safety.SensitiveApps
import java.security.MessageDigest
import kotlin.math.roundToInt

data class ElementBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    fun centerX(): Int = (left + right) / 2
    fun centerY(): Int = (top + bottom) / 2
    fun height(): Int = bottom - top
}

data class ElementSnapshot(
    val id: Int,
    val role: String,
    val label: String,
    val bounds: ElementBounds,
    val enabled: Boolean,
    val isPassword: Boolean,
    val packageName: String,
    val viewId: String = "",
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val node: AccessibilityNodeInfo? = null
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

    fun primaryPackage(): String = entries.values.firstOrNull { it.packageName.isNotBlank() }?.packageName.orEmpty()

    /**
     * Deterministic structural hash of the current accessibility tree for UI state diffing.
     */
    fun stateHash(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (e in entries.values) {
            val line = "${e.packageName}|${e.role}|${e.viewId}|${e.label}|" +
                "${e.bounds.left},${e.bounds.top},${e.bounds.right},${e.bounds.bottom}|" +
                "${e.enabled}|${e.checked}\n"
            digest.update(line.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Returns true when the accessibility tree is empty/sparse or contains a WebView/Canvas
     * where Vision (MediaProjection screenshot) is needed for accurate grounding.
     */
    fun needsVisionFallback(minActionable: Int = 3): Boolean {
        if (entries.isEmpty()) return true
        var actionableCount = 0
        for (e in entries.values) {
            val r = e.role.lowercase()
            if ("webview" in r || "surfaceview" in r || "textureview" in r || "canvas" in r) {
                return true
            }
            if (e.clickable || e.editable || e.scrollable || e.checkable) {
                actionableCount++
            }
        }
        return actionableCount < minActionable
    }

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
        val idPart = if (e.viewId.isNotBlank()) " id=${e.viewId}" else ""
        val flags = buildList {
            if (e.clickable) add("clickable")
            if (e.editable) add("editable")
            if (e.scrollable) add("scrollable")
            if (e.checkable) add(if (e.checked) "checked" else "unchecked")
            if (!e.enabled) add("disabled")
        }
        val flagsPart = if (flags.isNotEmpty()) " (${flags.joinToString(",")})" else ""
        "#${e.id} ${e.role} \"${e.label.take(60)}\"$idPart $rectStr$flagsPart"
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
                val actionable = node.isClickable || node.isEditable || node.isFocusable || node.isCheckable || node.isScrollable
                val directLabel = (node.text ?: node.contentDescription ?: node.hintText ?: "").toString().trim()
                val label = if (directLabel.isNotEmpty() || !actionable) {
                    directLabel
                } else {
                    collectDescendantText(node)
                }
                if (visible && (actionable || label.isNotEmpty())) {
                    val role = node.className?.toString()?.substringAfterLast('.') ?: "View"
                    val pkg = node.packageName?.toString().orEmpty()
                    val rawId = node.viewIdResourceName.orEmpty()
                    val shortId = rawId.substringAfterLast(":id/", rawId).substringAfterLast('/', rawId)
                    val safeLabel = when {
                        node.isPassword -> "[password]"
                        SensitiveApps.isSensitivePackage(pkg) && node.isEditable -> "[sensitive-field]"
                        else -> SensitiveApps.scrubPii(label)
                    }
                    map[nextId] = ElementSnapshot(
                        id = nextId,
                        role = role,
                        label = safeLabel,
                        bounds = ElementBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
                        enabled = node.isEnabled,
                        isPassword = node.isPassword,
                        packageName = pkg,
                        viewId = shortId,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        checkable = node.isCheckable,
                        checked = node.isChecked,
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
            val node = expected.node ?: return true
            if (!node.refresh()) return true
            val nowBounds = Rect()
            node.getBoundsInScreen(nowBounds)
            val nowRole = node.className?.toString()?.substringAfterLast('.') ?: "View"
            return nowRole != expected.role ||
                nowBounds.left != expected.bounds.left ||
                nowBounds.top != expected.bounds.top ||
                nowBounds.right != expected.bounds.right ||
                nowBounds.bottom != expected.bounds.bottom
        }
    }
}
