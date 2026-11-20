package com.clahbot.diag

import android.content.Context
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File

/**
 * Where diagnostic evidence lives on the device.
 *
 * Everything is kept under `filesDir/diag/<session-id>/`, apart from the
 * ordinary application log: a diagnostic run never writes OCR text, images or
 * coordinates into `autoclash_events.log`, and nothing is ever uploaded.
 *
 * A session folder holds:
 *  - `manifest.json` — the machine-readable evidence (coordinates, OCR lines,
 *    fraction candidates, face scores, screen state, list-panel geometry);
 *  - `README.txt` — what the folder is and how to pull it;
 *  - `frame-N.jpg`, `strip-N.jpg`, `panel-N.jpg`, `face-N-M.jpg` — the pixels,
 *    when image saving is enabled and the storage budget allows them.
 *
 * Retention is bounded by [DiagStoragePolicy]: old sessions are evicted so the
 * folder can never grow without limit.
 */
class DiagArtifactStore(
    private val context: Context,
    private val policy: DiagStoragePolicy,
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
) {

    /** The diagnostic root: `filesDir/diag`. */
    fun root(): File = File(context.filesDir, ROOT_DIR)

    /** Creates (and returns) the folder for one session. */
    fun newSessionDir(id: String): File {
        val dir = File(root(), id)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** Every session folder, newest first. */
    fun listSessions(): List<File> {
        val children = root().listFiles { file -> file.isDirectory } ?: return emptyList()
        return children.sortedByDescending { it.name }
    }

    /**
     * Writes the manifest and the README for a finished session, then evicts
     * old sessions so the folder stays inside its budget.
     */
    fun write(session: DiagSession): DiagWriteResult {
        val dir = File(root(), session.id)
        if (!dir.exists() && !dir.mkdirs()) {
            return DiagWriteResult(
                directoryPath = dir.absolutePath,
                manifestPath = "",
                imageCount = 0,
                totalBytes = 0L,
                skipped = true,
                error = "could not create ${dir.absolutePath}"
            )
        }
        val manifest = File(dir, MANIFEST_NAME)
        val json = gson.toJson(session)
        manifest.writeText(json, Charsets.UTF_8)
        File(dir, README_NAME).writeText(readme(session), Charsets.UTF_8)
        val images = session.observations.flatMap { it.images }
        val total = images.sumOf { it.bytes } + manifest.length() +
            File(dir, README_NAME).length()
        evict()
        return DiagWriteResult(
            directoryPath = dir.absolutePath,
            manifestPath = manifest.absolutePath,
            imageCount = images.size,
            totalBytes = total,
            skipped = false,
            error = null
        )
    }

    /**
     * Deletes the oldest sessions until the folder holds at most
     * [DiagStoragePolicy.maxSessions] of them and at most
     * [DiagStoragePolicy.maxTotalBytes] in total.
     */
    fun evict() {
        val sessions = listSessions()
        val keep = policy.sessionsToKeep(sessions.map { it.name })
        for (session in sessions) {
            if (!keep.contains(session.name)) deleteRecursively(session)
        }
        var total = listSessions().sumOf { directorySize(it) }
        for (session in listSessions().reversed()) {
            if (total <= policy.maxTotalBytes) break
            val size = directorySize(session)
            deleteRecursively(session)
            total -= size
        }
    }

    private fun deleteRecursively(file: File) {
        file.listFiles()?.forEach { child -> deleteRecursively(child) }
        file.delete()
    }

    private fun directorySize(dir: File): Long =
        dir.listFiles()?.sumOf { child ->
            if (child.isDirectory) directorySize(child) else child.length()
        } ?: 0L

    private fun readme(session: DiagSession): String = buildString {
        appendLine("AutoClash read-only diagnostic capture")
        appendLine("session: ${session.id}")
        appendLine("started: ${session.startedAtMillis}")
        appendLine("captures: ${session.observations.size} " +
            "(${session.successfulCaptures} usable, ${session.failedCaptures} failed)")
        appendLine("images: ${if (session.imagesEnabled) "enabled" else "disabled"}")
        appendLine()
        appendLine("No gesture was dispatched by this capture. The screen was only read.")
        appendLine("Pull with:")
        appendLine("  adb exec-out run-as com.clahbot tar -cf - files/diag/${session.id} > diag-${session.id}.tar")
        appendLine("or per file:")
        appendLine("  adb exec-out run-as com.clahbot cat files/diag/${session.id}/manifest.json")
        appendLine()
        appendLine("manifest.json holds: coordinate spaces, OCR lines with boxes,")
        appendLine("every fraction candidate, builder-face scores, the screen-state")
        appendLine("classification with its visible anchors, and the list-panel geometry.")
    }

    companion object {
        /** The diagnostic folder inside the app's private files directory. */
        const val ROOT_DIR = "diag"
        const val MANIFEST_NAME = "manifest.json"
        const val README_NAME = "README.txt"
    }
}
