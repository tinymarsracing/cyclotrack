package com.kvl.cyclotrack

import android.content.Context
import android.net.Uri
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager

internal object LocalRideBackup {
    const val WORK_NAME = "local_ride_backup"
    private const val PREFERENCES = "local_ride_backup"
    private const val FOLDER = "folder_uri"
    private const val STATUS = "status"

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun folder(context: Context): Uri? =
        preferences(context).getString(FOLDER, null)?.let(Uri::parse)

    fun setFolder(context: Context, uri: Uri?) {
        preferences(context).edit().apply {
            putString(FOLDER, uri?.toString())
            remove(STATUS)
        }.apply()
    }

    fun status(context: Context): String? = preferences(context).getString(STATUS, null)

    fun setStatus(context: Context, message: String) {
        preferences(context).edit().putString(STATUS, message).apply()
    }

    fun enqueue(context: Context) {
        if (folder(context) == null) return
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<LocalRideBackupWorker>().build(),
        )
    }
}
