package com.kvl.cyclotrack

import android.content.Context
import android.util.Log
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.common.api.Scope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

private const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
private const val DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
private const val DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
private const val FOLDER_MIME = "application/vnd.google-apps.folder"
private const val LOG_TAG = "DriveApiService"

fun hasDrivePermission(context: Context): Boolean {
    val account = GoogleSignIn.getLastSignedInAccount(context) ?: return false
    return GoogleSignIn.hasPermissions(account, Scope(DRIVE_FILE_SCOPE))
}

fun getDriveAuthToken(context: Context): String? {
    val account = GoogleSignIn.getLastSignedInAccount(context) ?: return null
    return try {
        GoogleAuthUtil.getToken(context, account.account!!, "oauth2:$DRIVE_FILE_SCOPE")
    } catch (e: Exception) {
        Log.e(LOG_TAG, "Failed to get Drive auth token", e)
        null
    }
}

fun getOrCreateDriveFolder(client: OkHttpClient, token: String, folderName: String): String? {
    val encodedQuery = java.net.URLEncoder.encode(
        "name='$folderName' and mimeType='$FOLDER_MIME' and trashed=false", "UTF-8"
    )
    val searchReq = Request.Builder()
        .url("$DRIVE_API_BASE/files?q=$encodedQuery&fields=files(id)")
        .addHeader("Authorization", "Bearer $token")
        .build()

    client.newCall(searchReq).execute().use { response ->
        if (!response.isSuccessful) {
            Log.e(LOG_TAG, "Drive folder search failed: ${response.code}")
            return null
        }
        val files = JSONObject(response.body!!.string()).getJSONArray("files")
        if (files.length() > 0) return files.getJSONObject(0).getString("id")
    }

    val createBody = JSONObject().apply {
        put("name", folderName)
        put("mimeType", FOLDER_MIME)
    }.toString().toRequestBody("application/json".toMediaType())

    val createReq = Request.Builder()
        .url("$DRIVE_API_BASE/files")
        .addHeader("Authorization", "Bearer $token")
        .post(createBody)
        .build()

    client.newCall(createReq).execute().use { response ->
        if (!response.isSuccessful) {
            Log.e(LOG_TAG, "Drive folder creation failed: ${response.code}")
            return null
        }
        return JSONObject(response.body!!.string()).getString("id")
    }
}

fun uploadFileToDrive(
    client: OkHttpClient,
    token: String,
    folderId: String,
    fileName: String,
    bytes: ByteArray,
): Boolean {
    val boundary = "cyclotrack_${System.currentTimeMillis()}"
    val metadata = JSONObject().apply {
        put("name", fileName)
        put("parents", JSONArray().put(folderId))
    }.toString().toByteArray(Charsets.UTF_8)

    val header = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".toByteArray()
    val middle = "\r\n--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray()
    val footer = "\r\n--$boundary--".toByteArray()
    val body = (header + metadata + middle + bytes + footer)
        .toRequestBody("multipart/related; boundary=$boundary".toMediaType())

    val req = Request.Builder()
        .url("$DRIVE_UPLOAD_BASE/files?uploadType=multipart")
        .addHeader("Authorization", "Bearer $token")
        .post(body)
        .build()

    client.newCall(req).execute().use { response ->
        if (!response.isSuccessful) {
            Log.e(LOG_TAG, "Drive upload failed: ${response.code} — ${response.body?.string()}")
            return false
        }
        Log.i(LOG_TAG, "Uploaded $fileName to Drive folder $folderId")
        return true
    }
}
