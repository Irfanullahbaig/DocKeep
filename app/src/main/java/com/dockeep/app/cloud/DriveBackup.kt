package com.dockeep.app.cloud

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant

/** The DocKeep backup file in the user's Drive. */
data class DriveBackupFile(val id: String, val modifiedAt: Long?, val sizeBytes: Long?)

sealed interface DriveAccess {
    data class Granted(val token: String) : DriveAccess
    /** The user has to approve Drive access once; launch this and pass the result to [DriveBackup.tokenFrom]. */
    data class NeedsConsent(val intent: PendingIntent) : DriveAccess
}

/**
 * Stores one backup zip in the user's own Google Drive, in the hidden app data folder.
 *
 * - Free for the user and for the app owner: it counts against the user's Drive storage.
 * - Private: only DocKeep can see the app data folder. It doesn't show up in the user's Drive
 *   file list, other apps can't read it, and the app owner never receives the files.
 * - Uses the `drive.appdata` scope, which can't see any of the user's other Drive files.
 */
class DriveBackup(private val context: Context) {

    suspend fun requestAccess(): DriveAccess {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(SCOPE_APP_DATA)))
            .build()
        val result = try {
            Identity.getAuthorizationClient(context).authorize(request).await()
        } catch (error: ApiException) {
            throw CloudException("Couldn’t connect to Google Drive. Check your internet and try again.", error)
        }
        val pending = result.pendingIntent
        if (result.hasResolution() && pending != null) return DriveAccess.NeedsConsent(pending)
        val token = result.accessToken ?: throw CloudException("Google Drive didn’t allow access. Try again.")
        return DriveAccess.Granted(token)
    }

    fun tokenFrom(data: Intent?): String {
        val result = try {
            Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
        } catch (error: ApiException) {
            throw CloudException("Google Drive access wasn’t allowed.", error)
        }
        return result.accessToken ?: throw CloudException("Google Drive access wasn’t allowed.")
    }

    suspend fun find(token: String): DriveBackupFile? = withContext(Dispatchers.IO) {
        val query = URLEncoder.encode("name = '$FILE_NAME' and trashed = false", "UTF-8")
        val url = "$API/files?spaces=appDataFolder&q=$query&orderBy=modifiedTime%20desc" +
            "&fields=files(id,modifiedTime,size)&pageSize=10"
        val body = request(token, "GET", url).readText()
        val files = Json.parseToJsonElement(body).jsonObject["files"]?.jsonArray.orEmpty()
        files.firstOrNull()?.jsonObject?.toBackupFile()
    }

    /** Uploads [file], replacing the previous backup. Drive swaps it in only when the upload completes. */
    suspend fun upload(token: String, file: File) = withContext(Dispatchers.IO) {
        val existing = find(token)
        val (method, url, metadata) = if (existing == null) {
            Triple("POST", "$UPLOAD/files?uploadType=resumable", """{"name":"$FILE_NAME","parents":["appDataFolder"]}""")
        } else {
            Triple("PATCH", "$UPLOAD/files/${existing.id}?uploadType=resumable", "{}")
        }
        val session = open(token, method, url).apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Upload-Content-Type", MIME_ZIP)
            setRequestProperty("X-Upload-Content-Length", file.length().toString())
        }
        session.outputStream.use { it.write(metadata.toByteArray()) }
        val location = session.checked().getHeaderField("Location")
            ?: throw IOException("Drive didn't start the upload.")
        session.disconnect()

        val put = (URL(location).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setFixedLengthStreamingMode(file.length())
            setRequestProperty("Content-Type", MIME_ZIP)
        }
        file.inputStream().use { input -> put.outputStream.use { input.copyTo(it) } }
        put.checked().disconnect()
    }

    suspend fun download(token: String, backup: DriveBackupFile, dest: File) = withContext(Dispatchers.IO) {
        dest.parentFile?.mkdirs()
        val connection = request(token, "GET", "$API/files/${backup.id}?alt=media")
        connection.inputStream.use { input -> dest.outputStream().use { input.copyTo(it) } }
        connection.disconnect()
    }

    suspend fun delete(token: String) = withContext(Dispatchers.IO) {
        val backup = find(token) ?: return@withContext
        request(token, "DELETE", "$API/files/${backup.id}").disconnect()
    }

    private fun request(token: String, method: String, url: String): HttpURLConnection =
        open(token, method, url).checked()

    private fun open(token: String, method: String, url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            if (method == "PATCH") {
                // HttpURLConnection has no PATCH; Google APIs accept this override.
                requestMethod = "POST"
                setRequestProperty("X-HTTP-Method-Override", "PATCH")
            } else {
                requestMethod = method
            }
            setRequestProperty("Authorization", "Bearer $token")
        }

    private fun HttpURLConnection.checked(): HttpURLConnection {
        val code = try {
            responseCode
        } catch (error: IOException) {
            throw CloudException("No internet connection. Try again when you’re online.", error)
        }
        if (code in 200..299) return this
        val detail = runCatching { errorStream?.bufferedReader()?.readText() }.getOrNull()
        disconnect()
        throw when (code) {
            401 -> CloudException("Google Drive sign-in expired. Try again.")
            403 -> if (detail?.contains("storageQuotaExceeded") == true) {
                CloudException("Your Google Drive is full. Free up space and try again.")
            } else {
                CloudException("Google Drive refused the request. Try again later.")
            }
            404 -> CloudException("No DocKeep backup was found in Google Drive.")
            else -> CloudException("Google Drive had a problem ($code). Try again later.")
        }
    }

    private fun HttpURLConnection.readText(): String = inputStream.bufferedReader().use { it.readText() }

    private fun JsonObject.toBackupFile(): DriveBackupFile? {
        val id = this["id"]?.jsonPrimitive?.content ?: return null
        val modified = this["modifiedTime"]?.jsonPrimitive?.content
            ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
        val size = this["size"]?.jsonPrimitive?.content?.toLongOrNull()
        return DriveBackupFile(id, modified, size)
    }

    companion object {
        const val SCOPE_APP_DATA = "https://www.googleapis.com/auth/drive.appdata"
        private const val FILE_NAME = "dockeep-backup.zip"
        private const val MIME_ZIP = "application/zip"
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
        private const val TIMEOUT_MS = 60_000
    }
}
