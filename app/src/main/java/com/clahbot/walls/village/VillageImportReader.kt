package com.clahbot.walls.village

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Reads one user-selected village JSON document through Android's SAF. */
object VillageImportReader {

    sealed interface Result {
        data class Text(val json: String) : Result
        data class Failure(val reason: String) : Result
    }

    suspend fun read(context: Context, uri: Uri): Result = withContext(Dispatchers.IO) {
        val stream = runCatching {
            context.contentResolver.openInputStream(uri)
        }.getOrNull()
            ?: return@withContext Result.Failure("could not open the selected file")

        try {
            stream.use { input ->
                val bytes = readBounded(input)
                Result.Text(String(bytes, Charsets.UTF_8))
            }
        } catch (error: Exception) {
            val message = error.message ?: error.javaClass.simpleName
            Result.Failure(
                if (message.contains("too large", ignoreCase = true)) {
                    "village JSON is too large (maximum ${VillageProfileRepository.MAX_IMPORT_BYTES} bytes)"
                } else {
                    "could not read the selected file: $message"
                }
            )
        }
    }

    private fun readBounded(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > VillageProfileRepository.MAX_IMPORT_BYTES) {
                throw IllegalArgumentException("village JSON is too large")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }
}
