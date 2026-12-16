package com.thedirepack.constructioncalc.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/** A project file (`Name.project.json`): plain pretty-printed JSON wrapping one [Project]. */
@Serializable
data class ProjectDocument(
    val format: String = ProjectCodec.FORMAT,
    val version: Int = ProjectCodec.VERSION,
    @SerialName("exported_at") val exportedAt: Long? = null,
    val app: String = "Construction Calc",
    val project: Project,
)

class ProjectFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

object ProjectCodec {
    const val FORMAT = "construction-calc/project"
    const val VERSION = 1
    /** Files are ordinary JSON; the suffix just makes a project file recognizable by name. */
    const val FILE_SUFFIX = ".project.json"
    const val MIME_TYPE = "application/json"

    /**
     * Files are decoded strictly: an invalid enum or a null where a value is required is damage,
     * not a default to silently substitute. Unknown fields are ignored for compatibility with
     * older/removed fields within this file version; a breaking change bumps [VERSION] instead.
     */
    val json = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    // Null can represent a deliberate clear on fields whose missing value has a non-null default.
    internal val fileJson = Json(json) { explicitNulls = true }

    fun encode(project: Project, exportedAt: Long? = null): String =
        fileJson.encodeToString(ProjectDocument.serializer(), ProjectDocument(exportedAt = exportedAt, project = project))

    fun decode(text: String): Project {
        val root = parseJsonObject(text, "This isn't a Construction Calc project file.")
        return decodeObject(root)
    }

    internal fun decodeObject(root: JsonObject): Project {
        root.requireFormat(FORMAT, "This isn't a Construction Calc project file.")
        root.requireSupportedVersion(VERSION, "project file")
        val document = try {
            json.decodeFromJsonElement(ProjectDocument.serializer(), root)
        } catch (e: SerializationException) {
            throw ProjectFormatException("This isn't a Construction Calc project file.", e)
        } catch (e: IllegalArgumentException) {
            throw ProjectFormatException("This project file is damaged.", e)
        }
        return document.project
    }

    internal fun parseJsonObject(text: String, notFileMessage: String): JsonObject {
        val element = try {
            json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw ProjectFormatException(notFileMessage, e)
        } catch (e: IllegalArgumentException) {
            throw ProjectFormatException(notFileMessage, e)
        }
        return element as? JsonObject ?: throw ProjectFormatException(notFileMessage)
    }

    internal fun JsonObject.requireFormat(expected: String, notFileMessage: String) {
        val format = this["format"] as? JsonPrimitive
        if (format == null || !format.isString || format.contentOrNull != expected) {
            throw ProjectFormatException(notFileMessage)
        }
    }

    internal fun JsonObject.requireSupportedVersion(latest: Int, kind: String) {
        val element = this["version"] ?: return
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw ProjectFormatException("This $kind is damaged.")
        }
        val version = primitive.intOrNull ?: throw ProjectFormatException("This $kind is damaged.")
        if (version > latest) {
            throw ProjectFormatException("This $kind was made by a newer version of Construction Calc.")
        }
        if (version < 1) {
            throw ProjectFormatException("This $kind has an unsupported version.")
        }
    }

    /** Sanitizes a display name into a safe file name stem (no path separators or control chars). */
    fun safeFileName(name: String, fallback: String = "Project"): String =
        name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), " ").trim().trimStart('.').ifEmpty { fallback }.take(60)

    /** A safe file name like `Smith Residence.project.json`. */
    fun fileName(project: Project): String = "${safeFileName(project.name)}$FILE_SUFFIX"
}

/** Encodes and decodes a tool's own input class to the [ProjectItem.inputs] object. */
object ToolInputs {
    val json = ProjectCodec.json

    inline fun <reified T> encode(value: T): JsonObject = json.encodeToJsonElement(value).jsonObject

    /** Null when the inputs can't be read (e.g. a file from an incompatible version). */
    inline fun <reified T> decode(inputs: JsonObject): T? =
        runCatching { json.decodeFromJsonElement<T>(inputs) }.getOrNull()
}
