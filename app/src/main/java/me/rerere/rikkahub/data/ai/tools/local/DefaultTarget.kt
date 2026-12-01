package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.net.Uri

/** Read the explicit device-local default from Etar using existing read permissions. */
internal fun readEtarDefaultTarget(context: Context, kind: String): Long? {
    val authority = "ws.xsoh.etar.defaults"
    if (context.packageManager.resolveContentProvider(authority, 0)?.packageName != "ws.xsoh.etar") return null
    return context.contentResolver.query(
        Uri.parse("content://$authority/$kind"), arrayOf("_id"), null, null, null
    )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0).takeIf { it > 0 } else null }
}

/** Never silently pick among multiple candidates. */
internal fun resolveDefaultTarget(candidates: List<Long>, preferred: Long?): Long? =
    preferred?.takeIf { it in candidates } ?: candidates.singleOrNull()
