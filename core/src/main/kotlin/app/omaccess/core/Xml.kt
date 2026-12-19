package app.omaccess.core

/**
 * just enough XML for the camera's two small answers (caminfo, commandlist), without a parser library: Android's and the
 * JVM's XML APIs differ, and these documents are tiny and flat.
 */
internal object Xml {
    /** the text of the first <tag>…</tag>, trimmed, or null */
    fun firstText(xml: String, tag: String): String? {
        val m = Regex("<$tag(?:\\s[^>]*)?>([^<]*)</$tag>").find(xml) ?: return null
        return unescape(m.groupValues[1].trim()).ifEmpty { null }
    }

    /** the value of [attr] on every <tag …> */
    fun attrValues(xml: String, tag: String, attr: String): List<String> =
        Regex("<$tag\\s[^>]*\\b$attr\\s*=\\s*[\"']([^\"']*)[\"']").findAll(xml).map { unescape(it.groupValues[1]) }.toList()

    /** [s] safe inside an element */
    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** the inside of every <tag>…</tag> */
    fun blocks(xml: String, tag: String): List<String> =
        Regex("<$tag(?:\\s[^>]*)?>([\\s\\S]*?)</$tag>").findAll(xml).map { it.groupValues[1] }.toList()

    fun unescape(s: String) =
        s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}
