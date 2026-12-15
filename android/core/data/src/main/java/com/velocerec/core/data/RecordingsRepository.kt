package com.velocerec.core.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.velocerec.core.model.RecordingItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Repositorio de biblioteca multimedia y creación de archivos MP4 compatible con Android 9+ (API 28+).
 *
 * Lógica contenida aquí:
 * - Crea el archivo destino MP4 entregando un `ParcelFileDescriptor` listo para pasarse al
 *   `AMediaMuxer` nativo en Rust:
 *   * En Android 10+ (API 29+) utiliza Scoped Storage con `IS_PENDING` en `Movies/VeloceRec`.
 *   * En Android 9 (API 28) crea el archivo en `Movies/VeloceRec` o almacenamiento de la app
 *     y lo registra con `MediaScannerConnection` al terminar.
 * - Consulta y elimina grabaciones existentes en `Dispatchers.IO` sin bloquear la UI.
 */

data class OutputTarget(
    val pfd: ParcelFileDescriptor,
    val contentUri: Uri?,
    val legacyFile: File?,
    val displayName: String
)

class RecordingsRepository(private val context: Context) {

    suspend fun createOutputTarget(): OutputTarget = withContext(Dispatchers.IO) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "VeloceRec_$stamp.mp4"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/VeloceRec"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection =
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = context.contentResolver.insert(collection, values)
                ?: error("No se pudo crear entrada MediaStore para $fileName")
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                ?: error("No se pudo abrir FileDescriptor para $uri")
            OutputTarget(pfd = pfd, contentUri = uri, legacyFile = null, displayName = fileName)
        } else {
            // Compatibilidad explícita para Android 9 (API 28)
            val moviesDir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                    ?: context.filesDir,
                "VeloceRec"
            ).apply { mkdirs() }
            val outFile = File(moviesDir, fileName)
            val pfd = ParcelFileDescriptor.open(
                outFile,
                ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_READ_WRITE or
                    ParcelFileDescriptor.MODE_TRUNCATE
            )
            OutputTarget(pfd = pfd, contentUri = null, legacyFile = outFile, displayName = fileName)
        }
    }

    suspend fun finalizeOutputTarget(target: OutputTarget) = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target.contentUri != null) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            runCatching {
                context.contentResolver.update(target.contentUri, values, null, null)
            }
        } else if (target.legacyFile != null && target.legacyFile.exists()) {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(target.legacyFile.absolutePath),
                arrayOf("video/mp4"),
                null
            )
        }
    }

    suspend fun loadRecordings(): List<RecordingItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<RecordingItem>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.WIDTH,
                MediaStore.Video.Media.HEIGHT,
                MediaStore.Video.Media.DATE_ADDED
            )
            val selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
            val selectionArgs = arrayOf("VeloceRec_%")
            val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"

            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val wCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
                val hCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    items.add(
                        RecordingItem(
                            id = id,
                            displayName = cursor.getString(nameCol) ?: "VeloceRec.mp4",
                            contentUri = uri.toString(),
                            durationMs = cursor.getLong(durCol),
                            sizeBytes = cursor.getLong(sizeCol),
                            width = cursor.getInt(wCol),
                            height = cursor.getInt(hCol),
                            dateAddedSec = cursor.getLong(dateCol)
                        )
                    )
                }
            }
        } else {
            val legacyDir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir,
                "VeloceRec"
            )
            legacyDir.listFiles { file -> file.extension.equals("mp4", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.forEachIndexed { index, file ->
                    items.add(
                        RecordingItem(
                            id = index.toLong() + 1L,
                            displayName = file.name,
                            contentUri = Uri.fromFile(file).toString(),
                            durationMs = 0L,
                            sizeBytes = file.length(),
                            width = 0,
                            height = 0,
                            dateAddedSec = file.lastModified() / 1000L
                        )
                    )
                }
        }

        items
    }

    suspend fun deleteRecording(item: RecordingItem): Boolean = withContext(Dispatchers.IO) {
        val uri = Uri.parse(item.contentUri)
        if (uri.scheme == "file") {
            uri.path?.let { File(it).delete() } ?: false
        } else {
            runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
        }
    }
}
