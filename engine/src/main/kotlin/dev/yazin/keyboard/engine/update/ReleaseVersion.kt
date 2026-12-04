package dev.yazin.keyboard.engine.update

import dev.yazin.keyboard.engine.voice.Json

/**
 * The update check's reading of GitHub's rolling release "latest": the version is the first dotted number of its title,
 * which the workflow android-apk.yml writes as "<versionName> (Build <n>, <date>)".
 */
object ReleaseVersion {
    private val DOTTED = Regex("\\d+(\\.\\d+)+")

    /** The first dotted number of [text] ("0.14.0" in "0.14.0 (Build 44, …)"), or null if it has none. */
    fun findIn(text: String?): String? = text?.let { DOTTED.find(it)?.value }

    /** Whether [candidate] is a higher version than [installed]: segment by segment as numbers, a missing segment is 0. */
    fun isNewer(candidate: String?, installed: String?): Boolean {
        val a = segments(candidate)
        val b = segments(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0L }
            val y = b.getOrElse(i) { 0L }
            if (x != y) return x > y
        }
        return false
    }

    /**
     * The version GitHub's reply (GET /repos/…/releases/tags/latest) offers, or null: a release without assets has nothing
     * to install, and a title without a version says nothing. Throws [IllegalArgumentException] for a reply that isn't JSON.
     */
    fun offered(releaseJson: String): String? {
        val release = Json.parse(releaseJson) as? Map<*, *> ?: return null
        if ((release["assets"] as? List<*>).isNullOrEmpty()) return null
        return findIn(release["name"] as? String)
    }

    /** Non-numeric segments ("1.2.x") count as 0. */
    private fun segments(version: String?): List<Long> =
        version?.trim()?.takeIf { it.isNotEmpty() }?.split('.')?.map { it.toLongOrNull() ?: 0L } ?: emptyList()
}
