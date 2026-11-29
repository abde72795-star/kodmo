package eu.kanade.tachiyomi.ui.reader.translate.font

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.core.common.preference.PreferenceStore
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class ImportedFont(
    val id: String,
    val name: String,
    val fileName: String,
    val sha256: String,
    /** Container the user imported, e.g. "woff". The stored file is always a plain TTF/OTF/TTC. */
    val format: String,
    val sizeBytes: Long,
)

sealed interface FontImportResult {
    data class Success(val font: ImportedFont) : FontImportResult
    data class Duplicate(val existing: ImportedFont) : FontImportResult
    data class Invalid(val reason: Reason) : FontImportResult

    enum class Reason { UNREADABLE, TOO_SMALL, TOO_LARGE, NOT_A_FONT, WOFF2_UNSUPPORTED, CORRUPTED }
}

/** Fonts imported by the user, kept in app storage so they survive restarts. */
class FontStore(
    context: Context,
    preferenceStore: PreferenceStore,
) {
    private val appContext = context.applicationContext
    private val dir = File(appContext.filesDir, "translation_fonts")
    private val json = Json { ignoreUnknownKeys = true }
    private val indexPref = preferenceStore.getString("pref_translation_fonts", "[]")
    private val typefaces = ConcurrentHashMap<String, Typeface>()

    fun fonts(): List<ImportedFont> = decode(indexPref.get())

    fun fontsFlow(): Flow<List<ImportedFont>> = indexPref.changes().map(::decode)

    fun file(id: String): File? {
        val font = fonts().firstOrNull { it.id == id } ?: return null
        return File(dir, font.fileName).takeIf { it.isFile }
    }

    fun typeface(id: String?): Typeface? {
        if (id.isNullOrBlank()) return null
        typefaces[id]?.let { return it }
        val file = file(id) ?: return null
        val loaded = Typeface.Builder(file).build() ?: return null
        typefaces[id] = loaded
        return loaded
    }

    fun displayNameOf(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    /** Reads, validates and stores a font from the file picker. Never keeps a file that Android cannot load. */
    fun import(uri: Uri): FontImportResult {
        val bytes = try {
            appContext.contentResolver.openInputStream(uri)?.use { it.readNBytes(MAX_BYTES + 1) }
        } catch (e: Exception) {
            null
        } ?: return FontImportResult.Invalid(FontImportResult.Reason.UNREADABLE)
        val name = displayNameOf(uri)?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Font"
        return importBytes(bytes, name)
    }

    fun importBytes(bytes: ByteArray, displayName: String): FontImportResult {
        if (bytes.size > MAX_BYTES) return FontImportResult.Invalid(FontImportResult.Reason.TOO_LARGE)
        if (bytes.size < MIN_BYTES) return FontImportResult.Invalid(FontImportResult.Reason.TOO_SMALL)
        val format = FontFormats.detect(bytes)
        val sfnt = try {
            when (format) {
                FontFormats.Format.UNKNOWN -> return FontImportResult.Invalid(FontImportResult.Reason.NOT_A_FONT)
                FontFormats.Format.WOFF2 -> return FontImportResult.Invalid(FontImportResult.Reason.WOFF2_UNSUPPORTED)
                FontFormats.Format.WOFF -> FontFormats.woffToSfnt(bytes)
                else -> bytes
            }
        } catch (e: FontFormats.InvalidFontException) {
            return FontImportResult.Invalid(FontImportResult.Reason.CORRUPTED)
        }
        val hash = sha256(sfnt)
        fonts().firstOrNull { it.sha256 == hash }?.let { return FontImportResult.Duplicate(it) }

        val extension = when (FontFormats.detect(sfnt)) {
            FontFormats.Format.OTF -> "otf"
            FontFormats.Format.TTC -> "ttc"
            else -> "ttf"
        }
        dir.mkdirs()
        val id = UUID.randomUUID().toString()
        val file = File(dir, "$id.$extension")
        try {
            file.writeBytes(sfnt)
            // Typeface.Builder returns null for files Android cannot parse.
            if (Typeface.Builder(file).build() == null) {
                file.delete()
                return FontImportResult.Invalid(FontImportResult.Reason.CORRUPTED)
            }
        } catch (e: Exception) {
            file.delete()
            return FontImportResult.Invalid(FontImportResult.Reason.CORRUPTED)
        }
        val font = ImportedFont(id, displayName, file.name, hash, format.extension, sfnt.size.toLong())
        indexPref.set(json.encodeToString(fonts() + font))
        return FontImportResult.Success(font)
    }

    fun rename(id: String, name: String) {
        if (name.isBlank()) return
        indexPref.set(json.encodeToString(fonts().map { if (it.id == id) it.copy(name = name.trim()) else it }))
    }

    fun delete(id: String) {
        val font = fonts().firstOrNull { it.id == id } ?: return
        File(dir, font.fileName).delete()
        typefaces.remove(id)
        indexPref.set(json.encodeToString(fonts().filterNot { it.id == id }))
    }

    private fun decode(raw: String): List<ImportedFont> =
        runCatching { json.decodeFromString<List<ImportedFont>>(raw) }.getOrDefault(emptyList())

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val MAX_BYTES = 30 * 1024 * 1024
        const val MIN_BYTES = 256
    }
}
