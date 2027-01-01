package com.example.procam

import android.app.AlertDialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore

data class MediaItem(val uri: Uri, val isVideo: Boolean, val dateAdded: Long)

private const val PREFS_NAME = "procam_gallery_prefs"
private const val KEY_GALLERY_PKG = "preferred_gallery_pkg"

/**
 * Returns the newest photo OR video in the main Photos / Camera folder (DCIM/Camera),
 * so the gallery thumbnail box beside the shutter button shows BOTH photos and videos!
 */
fun latestPhotoUri(context: Context): Uri? = latestMediaItem(context)?.uri

fun latestMediaItem(context: Context): MediaItem? {
    val cr = context.contentResolver
    var best: MediaItem? = null

    try {
        cr.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_ADDED),
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
            arrayOf("DCIM/Camera%"),
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val ts = c.getLong(1)
                best = MediaItem(
                    uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id),
                    isVideo = false,
                    dateAdded = ts
                )
            }
        }
    } catch (_: Exception) { }

    try {
        cr.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DATE_ADDED),
            "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?",
            arrayOf("DCIM/Camera%"),
            "${MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val ts = c.getLong(1)
                if (best == null || ts >= (best?.dateAdded ?: 0L)) {
                    best = MediaItem(
                        uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                        isVideo = true,
                        dateAdded = ts
                    )
                }
            }
        }
    } catch (_: Exception) { }

    return best
}

/**
 * Opens photos and videos in the user's preferred gallery app — ASKED ONLY ONCE
 * for ALL photos and videos, remembered permanently in SharedPreferences!
 * Never re-prompts per photo like Android's wildcard Intent chooser.
 */
fun openPhoto(context: Context, uri: Uri): Boolean {
    val isVideo = uri.toString().contains("/video/") ||
        (context.contentResolver.getType(uri)?.startsWith("video/") == true)
    val mime = if (isVideo) "video/mp4" else "image/jpeg"
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val savedPkg = prefs.getString(KEY_GALLERY_PKG, null)

    if (!savedPkg.isNullOrBlank()) {
        if (launchInPackage(context, uri, mime, savedPkg)) return true
        // Fallback: if saved app can't handle this specific media type (e.g. video), try without package
        // without clearing user's photo preference unless the app was uninstalled.
        if (!isPackageInstalled(context.packageManager, savedPkg)) {
            prefs.edit().remove(KEY_GALLERY_PKG).apply()
        } else {
            return launchDirect(context, uri, mime)
        }
    }

    // First time only: ask once via a clean in-app picker and save the choice permanently.
    val candidates = findGalleryApps(context, uri, mime)
    if (candidates.size == 1) {
        val pkg = candidates[0].first
        prefs.edit().putString(KEY_GALLERY_PKG, pkg).apply()
        return launchInPackage(context, uri, mime, pkg)
    }
    if (candidates.isEmpty()) {
        return launchDirect(context, uri, mime)
    }

    return try {
        val labels = candidates.map { it.second }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle("Open photos with (asked once)")
            .setItems(labels) { _, which ->
                val chosenPkg = candidates[which].first
                prefs.edit().putString(KEY_GALLERY_PKG, chosenPkg).apply()
                launchInPackage(context, uri, mime, chosenPkg)
            }
            .setNegativeButton("Cancel", null)
            .show()
        true
    } catch (_: Exception) {
        launchDirect(context, uri, mime)
    }
}

private fun isPackageInstalled(pm: PackageManager, pkg: String): Boolean = try {
    pm.getPackageInfo(pkg, 0)
    true
} catch (_: Exception) {
    false
}

private fun findGalleryApps(context: Context, uri: Uri, mime: String): List<Pair<String, String>> {
    val pm = context.packageManager
    val probe = Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, mime) }
    val seen = LinkedHashMap<String, String>()
    try {
        val list = pm.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
        for (ri in list) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == context.packageName || seen.containsKey(pkg)) continue
            val label = ri.loadLabel(pm).toString()
            seen[pkg] = label
        }
    } catch (_: Exception) { }
    return seen.entries.map { it.key to it.value }
}

private fun launchInPackage(context: Context, uri: Uri, mime: String, pkg: String): Boolean = try {
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        setPackage(pkg)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(view)
    true
} catch (_: Exception) {
    false
}

private fun launchDirect(context: Context, uri: Uri, mime: String): Boolean = try {
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(view)
    true
} catch (_: Exception) {
    false
}
