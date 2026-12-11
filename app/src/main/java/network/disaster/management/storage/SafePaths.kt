package network.disaster.management.storage

import java.io.File

/**
 * Helpers for handling filenames that arrived from an untrusted mesh peer.
 * A remote `fileName` must never be able to escape its media directory.
 */
object SafePaths {
    fun basename(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isEmpty() || base == "." || base == "..") return null
        if (base.any { it.code < 32 }) return null // control characters
        return base
    }

    /** Returns a file inside [dir], or null if the name tries to escape. */
    fun resolveInside(dir: File, name: String?): File? {
        val base = basename(name) ?: return null
        val target = File(dir.canonicalFile, base)
        return try {
            if (target.canonicalPath.startsWith(dir.canonicalPath + File.separator)) target else null
        } catch (_: Exception) {
            null
        }
    }
}
