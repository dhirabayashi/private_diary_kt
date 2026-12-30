package diary.web

import diary.framework.ui.FileRef
import diary.framework.ui.Ui
import diary.framework.ui.appScope
import diary.framework.ui.attr
import diary.framework.ui.await
import diary.framework.ui.classIf
import diary.framework.ui.cls
import diary.framework.ui.div
import diary.framework.ui.el
import diary.framework.ui.input
import diary.framework.ui.on
import diary.framework.ui.p
import diary.framework.ui.platform
import diary.framework.ui.queryClient
import diary.framework.ui.show
import diary.framework.ui.signal
import diary.framework.ui.text

const val MAX_IMAGE_BYTES = 20L * 1024 * 1024

/**
 * Adding images to an entry (the original's ImageUploader): drop files on the area or click it to
 * choose them. Files are checked here as the original did (an image type, at most 20MB; the server
 * checks again, by content), then uploaded one after another.
 */
fun Ui.imageUploader(api: EntriesApi, date: String) {
    val uploading = signal(false)
    val error = signal<String?>(null)
    val dragOver = signal(false)
    val queries = queryClient()
    val toast = toaster()
    val host = platform().host
    val app = appScope()

    fun valid(files: List<FileRef>): List<FileRef> = files.filter { f ->
        when {
            !f.type.startsWith("image/") -> { error.set("${f.name}: 画像ファイルのみ対応しています"); false }
            f.size > MAX_IMAGE_BYTES -> { error.set("${f.name}: ファイルサイズが大きすぎます（最大20MB）"); false }
            else -> true
        }
    }

    fun uploadAll(files: List<FileRef>) {
        if (uploading.peek()) return
        error.set(null)
        val ok = valid(files)
        if (ok.isEmpty()) return
        uploading.set(true)
        app.launch {
            try {
                for (f in ok) api.uploadImage(date, f).await()
            } catch (e: Exception) {
                toast.show((e as? ApiError)?.message ?: "画像のアップロードに失敗しました", error = true)
            } finally {
                // Also after a failure: the images before it were added.
                uploading.set(false)
                queries.invalidate(listOf("entry", date))
                queries.invalidate(listOf("entries"))
            }
        }
    }

    div(cls("uploader")) {
        el(
            "label", attr("for", "image-input"), cls("dropzone"), classIf("dropzone-over") { dragOver() }, classIf("dropzone-busy") { uploading() },
            on("dragover") { e -> e.preventDefault(); dragOver.set(true) },
            on("dragleave") { dragOver.set(false) },
            on("drop") { e -> e.preventDefault(); dragOver.set(false); uploadAll(e.files) },
        ) {
            show({ uploading() }, otherwise = {
                p(cls("dropzone-text")) { text("クリックまたはドラッグ&ドロップで画像を追加") }
                p(cls("dropzone-hint")) { text("JPEG, PNG, GIF, WebP（複数可）") }
            }) { p(cls("dropzone-text")) { text("アップロード中...") } }
        }
        var fileInput: Any? = null
        input(
            attr("id", "image-input"), attr("type", "file"), attr("accept", ".jpg,.jpeg,.png,.gif,.webp"), attr("multiple", ""), cls("visually-hidden"),
            diary.framework.ui.ref { fileInput = it },
            on("change") { e ->
                uploadAll(e.files)
                fileInput?.let { host.setProperty(it, "value", "") } // so the same file can be chosen again
            },
        )
        show({ error() != null }) { p(cls("field-error")) { text { error() ?: "" } } }
    }
}
