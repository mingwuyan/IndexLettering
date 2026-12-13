package com.example.indexlettering

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment

object StoragePermission {

    fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    fun requestIfNeeded(activity: Activity) {
        if (hasAllFilesAccess() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val intent = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            intent.data = Uri.parse("package:${activity.packageName}")
            activity.startActivity(intent)
        } catch (_: Exception) {
            try {
                activity.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Exception) {
            }
        }
    }
}
