package com.lazyexec.droidmcp

import android.graphics.Rect
import android.util.Xml
import android.view.accessibility.AccessibilityNodeInfo
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * Finding things on screen by what they say instead of by coordinates. One element list, read from the accessibility
 * service when it is connected (fast, works without root) or from a root `uiautomator dump` otherwise.
 */
object ScreenFind {
    /** One visible on-screen element. [tapX]/[tapY] is the center of its nearest clickable ancestor-or-self. */
    data class Element(
        val text: String, val desc: String, val id: String, val cls: String,
        val clickable: Boolean, val scrollable: Boolean, val editable: Boolean,
        val bounds: Rect, val tapX: Int, val tapY: Int,
    ) {
        /** Short label for replies, e.g. `Button "Send" id=send`. */
        fun label(): String = buildString {
            append(cls.substringAfterLast('.'))
            if (text.isNotEmpty()) append(" \"").append(text.take(80)).append('"')
            if (desc.isNotEmpty() && desc != text) append(" desc=\"").append(desc.take(80)).append('"')
            if (id.isNotEmpty()) append(" id=").append(id)
        }
    }

    /**
     * How a query matches. Plain text matches text or description, ignoring case, as a substring unless [exact].
     * `id:name` matches the resource id (the part after `:id/`) exactly.
     */
    class Query(raw: String, private val exact: Boolean) {
        private val byId = raw.startsWith("id:")
        private val q = (if (byId) raw.removePrefix("id:") else raw).trim()

        init { if (q.isEmpty()) throw InvalidParams("The text to look for is empty.") }

        fun matches(e: Element): Boolean = when {
            byId -> e.id.equals(q, ignoreCase = true)
            exact -> e.text.trim().equals(q, ignoreCase = true) || e.desc.trim().equals(q, ignoreCase = true)
            else -> e.text.contains(q, ignoreCase = true) || e.desc.contains(q, ignoreCase = true)
        }

        override fun toString() = if (byId) "id:$q" else "\"$q\""
    }

    /** Elements on screen now. [xmlDump] returns a uiautomator XML dump (root path); used only without accessibility. */
    fun elements(xmlDump: () -> String): List<Element> {
        val svc = DroidAccessibility.instance
        if (svc != null) {
            val out = ArrayList<Element>()
            val roots = svc.windows.mapNotNull { it.root }.filter { it.packageName != svc.packageName }
                .ifEmpty { listOfNotNull(svc.rootInActiveWindow) }
            for (r in roots) walk(r, null, out)
            return out
        }
        return fromXml(xmlDump())
    }

    /** Elements matching [query], best first: clickable ones, then top-to-bottom. */
    fun find(query: Query, xmlDump: () -> String): List<Element> =
        elements(xmlDump).filter(query::matches).sortedWith(compareBy({ !it.clickable }, { it.bounds.top }, { it.bounds.left }))

    /** A cheap fingerprint of what's on screen, to tell whether a scroll moved anything. */
    fun signature(list: List<Element>): Int = list.joinToString("|") { "${it.text}${it.desc}${it.bounds.top}" }.hashCode()

    /** The biggest scrollable area, which is almost always the list the user means. */
    fun mainScrollable(list: List<Element>): Element? =
        list.filter { it.scrollable && it.bounds.width() > 50 && it.bounds.height() > 50 }
            .maxByOrNull { it.bounds.width().toLong() * it.bounds.height() }

    private fun walk(n: AccessibilityNodeInfo, clickableAncestor: Rect?, out: MutableList<Element>) {
        if (out.size > 5000) return
        val r = Rect().also { n.getBoundsInScreen(it) }
        val tapArea = if (n.isClickable || n.isLongClickable) r else clickableAncestor
        if (n.isVisibleToUser && !r.isEmpty) {
            val t = n.text?.toString().orEmpty()
            val d = n.contentDescription?.toString().orEmpty()
            val id = n.viewIdResourceName.orEmpty().substringAfter(":id/")
            if (t.isNotEmpty() || d.isNotEmpty() || id.isNotEmpty() || n.isClickable || n.isScrollable || n.isEditable) {
                val tap = tapPoint(r, tapArea)
                out += Element(t, d, id, n.className?.toString().orEmpty(), n.isClickable, n.isScrollable, n.isEditable,
                    r, tap.first, tap.second)
            }
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, tapArea, out) }
    }

    private fun fromXml(xml: String): List<Element> {
        val out = ArrayList<Element>()
        val clickStack = ArrayDeque<Rect?>()
        val boundsRe = Regex("\\[(-?\\d+),(-?\\d+)]\\[(-?\\d+),(-?\\d+)]")
        try {
            val p = Xml.newPullParser().apply { setInput(StringReader(xml)) }
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.END_TAG && p.name == "node") { clickStack.removeLastOrNull(); continue }
                if (p.eventType != XmlPullParser.START_TAG || p.name != "node") continue
                fun attr(k: String) = p.getAttributeValue(null, k).orEmpty()
                val r = boundsRe.find(attr("bounds"))?.destructured?.let { (a, b, c, d) -> Rect(a.toInt(), b.toInt(), c.toInt(), d.toInt()) } ?: Rect()
                val clickable = attr("clickable") == "true" || attr("long-clickable") == "true"
                val tapArea = if (clickable) r else clickStack.lastOrNull()
                clickStack.addLast(tapArea)
                val t = attr("text"); val d = attr("content-desc"); val id = attr("resource-id").substringAfter(":id/")
                val cls = attr("class")
                val scrollable = attr("scrollable") == "true"
                val editable = cls.contains("EditText")
                if (r.isEmpty || (t.isEmpty() && d.isEmpty() && id.isEmpty() && !clickable && !scrollable && !editable)) continue
                val tap = tapPoint(r, tapArea)
                out += Element(t, d, id, cls, clickable, scrollable, editable, r, tap.first, tap.second)
            }
        } catch (e: Exception) {
            if (out.isEmpty()) throw ToolError("Could not read the screen (${e.message}). Use screenshot instead.")
        }
        return out
    }

    /**
     * Where to tap: the element's own center, unless it lies outside its clickable ancestor (labels drawn over a
     * bigger row), then the ancestor's center. Tapping the label's center usually lands on the row anyway.
     */
    private fun tapPoint(r: Rect, clickable: Rect?): Pair<Int, Int> {
        val cx = r.centerX(); val cy = r.centerY()
        if (clickable == null || clickable.contains(cx, cy)) return cx to cy
        return clickable.centerX() to clickable.centerY()
    }
}
