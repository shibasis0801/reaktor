package dev.shibasis.reaktor.media.files

import dev.shibasis.reaktor.media.gallery.MediaPick
import dev.shibasis.reaktor.media.pickFile

class JsFilePickerAdapter internal constructor(
    private val scope: dynamic,
) : FilePickerAdapter<Unit>(Unit) {
    constructor() : this(js("globalThis"))

    override suspend fun pick(mimeTypes: List<String>): MediaPick? = pickFile(
        accept = mimeTypes.joinToString(","),
        fallbackMimeType = "application/octet-stream",
        readLimit = readLimit,
        preparePhoto = false,
        scope = scope,
    )
}
