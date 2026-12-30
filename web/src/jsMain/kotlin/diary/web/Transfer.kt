package diary.web

import diary.framework.ui.FileRef
import diary.framework.ui.Location
import diary.framework.ui.Ui
import diary.framework.ui.appScope
import diary.framework.ui.attr
import diary.framework.ui.await
import diary.framework.ui.classIf
import diary.framework.ui.cls
import diary.framework.ui.div
import diary.framework.ui.each
import diary.framework.ui.el
import diary.framework.ui.h2
import diary.framework.ui.input
import diary.framework.ui.label
import diary.framework.ui.on
import diary.framework.ui.p
import diary.framework.ui.platform
import diary.framework.ui.prop
import diary.framework.ui.queryClient
import diary.framework.ui.ref
import diary.framework.ui.router
import diary.framework.ui.scope
import diary.framework.ui.show
import diary.framework.ui.signal
import diary.framework.ui.span
import diary.framework.ui.text

const val MAX_TEXT_BYTES = 10L * 1024 * 1024

/** Why an image of a ZIP was not imported (PLAN.md 2.6), in words. */
fun imageReason(code: String) = when (code) {
    "entry_skipped" -> "日記がすでにあるため、その日の画像は取り込みませんでした"
    "no_entry" -> "同じ日付のテキストがありません"
    "unsupported_format" -> "対応していない画像形式です"
    "unreadable" -> "画像を読み込めません（データが壊れているか、対応していない圧縮方式です）"
    "too_large" -> "ファイルサイズが大きすぎます（上限20MB）"
    "invalid_path" -> "画像の置き場所が images/yyyyMMdd/ の形ではありません"
    else -> code
}

/** A drop zone (a label for a hidden file input, so a click opens the file chooser). */
private fun Ui.fileZone(id: String, accept: String, hint: String, chosen: () -> String?, onFile: (FileRef) -> Unit) {
    val host = platform().host
    var node: Any? = null
    el("label", attr("for", id), cls("dropzone"),
        on("dragover") { e -> e.preventDefault() },
        on("drop") { e -> e.preventDefault(); e.files.firstOrNull()?.let(onFile) },
    ) {
        show({ chosen() != null }, otherwise = {
            p(cls("dropzone-text")) { text("クリックまたはドラッグ&ドロップ") }
            p(cls("dropzone-hint")) { text(hint) }
        }) { p(cls("dropzone-file")) { text { chosen() ?: "" } } }
    }
    input(attr("id", id), attr("type", "file"), attr("accept", accept), cls("visually-hidden"), ref { node = it },
        on("change") { e -> e.files.firstOrNull()?.let(onFile); node?.let { host.setProperty(it, "value", "") } })
}

/** The import page (the original's ImportPage): a ZIP of many entries, or one text file. */
fun Ui.importPage(api: EntriesApi) {
    val r = router()
    val toast = toaster()
    val queries = queryClient()
    val here = scope()
    val app = appScope()

    // --- ZIP ---
    val zipFile = signal<FileRef?>(null)
    val zipBusy = signal(false)
    val zipResult = signal<EntriesApi.ZipResult?>(null)

    fun chooseZip(f: FileRef) {
        when {
            !f.name.lowercase().endsWith(".zip") -> toast.show(".zip ファイルのみ対応しています", error = true)
            // No size check here: the limit is a setting of the server (DIARY_ZIP_MAX_BYTES), which answers 413.
            else -> { zipFile.set(f); zipResult.set(null) }
        }
    }

    fun importZip() {
        val f = zipFile.peek() ?: return
        if (zipBusy.peek()) return
        zipBusy.set(true)
        app.launch {
            val result = try {
                api.importZip(f).await()
            } catch (e: Exception) {
                toast.show((e as? ApiError)?.message ?: "インポートに失敗しました", error = true)
                return@launch
            } finally {
                zipBusy.set(false)
            }
            zipResult.set(result)
            queries.invalidate(listOf("entries"))
            queries.invalidate(listOf("entry"))
            if (result.imported > 0) toast.show("${result.imported}件インポートしました") else toast.show("インポートできる日記がありませんでした", error = true)
        }
    }

    // --- one text file ---
    val file = signal<FileRef?>(null)
    val busy = signal(false)
    val pending = signal<FileRef?>(null)

    fun chooseText(f: FileRef) {
        when {
            !f.name.endsWith(".txt") -> toast.show(".txt ファイルのみ対応しています", error = true)
            f.size > MAX_TEXT_BYTES -> toast.show("ファイルサイズが大きすぎます（上限10MB）", error = true)
            else -> { file.set(f); pending.set(null) }
        }
    }

    fun importText(f: FileRef, overwrite: Boolean) {
        if (busy.peek()) return
        busy.set(true)
        app.launch {
            val entry = try {
                api.importText(f, overwrite).await()
            } catch (e: Exception) {
                toast.show((e as? ApiError)?.message ?: "インポートに失敗しました", error = true)
                return@launch
            } finally {
                busy.set(false)
            }
            if (entry == null) { pending.set(f); return@launch }
            queries.invalidate(listOf("entries"))
            queries.invalidate(listOf("entry", entry.date))
            toast.show("${f.name} をインポートしました")
            if (here.active) r.navigate("/" + entry.date)
        }
    }

    page("インポート") {
        div(cls("narrow", "stack-lg")) {
            el("section", cls("stack")) {
                h2(cls("subtitle")) { text("ZIP一括インポート") }
                p(cls("help")) {
                    el("code") { text("yyyyMMdd.txt") }
                    text(" ファイルを含むZIPをアップロードすると、一括で登録されます。ディレクトリ構造は無視されます。エクスポートしたZIPの ")
                    el("code") { text("images/") }
                    text(" の画像も、一緒に登録された日記に取り込まれます。")
                }
                fileZone("zip-input", ".zip", ".zip ファイル", { zipFile()?.name }, ::chooseZip)
                show({ zipFile() != null && zipResult() == null }) {
                    el("button", attr("type", "button"), cls("btn", "btn-primary"), prop("disabled") { zipBusy() }, on("click") { importZip() }) {
                        text { if (zipBusy()) "インポート中..." else "一括インポートする" }
                    }
                }
                show({ zipResult() != null }) {
                    val res = { zipResult()!! }
                    div(cls("stack")) {
                        p { span(cls("strong")) { text { "${res().imported}件" } }; text(" インポートしました。") }
                        show({ res().imagesImported > 0 }) { p { text { "画像 ${res().imagesImported} 枚を取り込みました。" } } }
                        show({ res().skipped.isNotEmpty() }) {
                            div(cls("warning")) {
                                p(cls("warning-title")) { text("以下の日付はスキップされました（既に日記が存在します）") }
                                el("ul") { each({ res().skipped.distinct() }, key = { it }) { d -> el("li") { text { d() } } } }
                            }
                        }
                        show({ res().imagesSkipped.isNotEmpty() }) {
                            div(cls("warning")) {
                                p(cls("warning-title")) { text("取り込まなかった画像") }
                                el("ul") {
                                    // By position: an archive can hold the same path twice.
                                    each({ res().imagesSkipped.withIndex().toList() }, key = { it.index }) { s ->
                                        el("li") { el("code") { text { s().value.first } }; text { "：" + imageReason(s().value.second) } }
                                    }
                                }
                            }
                        }
                        el("button", attr("type", "button"), cls("btn", "btn-secondary"), on("click") { zipFile.set(null); zipResult.set(null) }) { text("別のファイルをインポート") }
                    }
                }
            }
            el("hr", cls("rule"))
            el("section", cls("stack")) {
                h2(cls("subtitle")) { text("単一ファイルインポート") }
                p(cls("help")) {
                    el("code") { text("yyyyMMdd.txt") }
                    text(" 形式のファイルをアップロードすると、ファイル名の日付で日記として登録されます。")
                }
                fileZone("txt-input", ".txt", ".txt ファイル", { file()?.name }, ::chooseText)
                show({ file() != null && pending() == null }) {
                    el("button", attr("type", "button"), cls("btn", "btn-primary"), prop("disabled") { busy() }, on("click") { file.peek()?.let { importText(it, false) } }) {
                        text { if (busy()) "インポート中..." else "インポートする" }
                    }
                }
                show({ pending() != null }) {
                    div(cls("warning")) {
                        p(cls("warning-title")) { text("この日付にはすでに日記が存在します。上書きしますか？") }
                        div(cls("row-tight")) {
                            el("button", attr("type", "button"), cls("btn", "btn-danger", "overwrite"), prop("disabled") { busy() }, on("click") { pending.peek()?.let { importText(it, true) } }) { text("上書きする") }
                            el("button", attr("type", "button"), cls("btn", "btn-secondary"), on("click") { pending.set(null); file.set(null) }) { text("キャンセル") }
                        }
                    }
                }
            }
        }
    }
}

/** The export page (the original's ExportPage): an optional range, and a link that downloads the ZIP. */
fun Ui.exportPage() {
    val from = signal("")
    val to = signal("")
    page("データエクスポート") {
        div(cls("narrow", "stack")) {
            p(cls("help")) { text("日記データをZIPファイルとしてダウンロードします。期間を指定しない場合は全件エクスポートされます。") }
            div(cls("panel", "stack")) {
                div(cls("field")) {
                    label(attr("for", "from"), cls("label")) { text("開始日（任意）") }
                    input(attr("id", "from"), attr("type", "date"), cls("input"), prop("value") { from() }, on("input") { e -> from.set(e.targetValue ?: "") })
                }
                div(cls("field")) {
                    label(attr("for", "to"), cls("label")) { text("終了日（任意）") }
                    input(attr("id", "to"), attr("type", "date"), cls("input"), prop("value") { to() }, on("input") { e -> to.set(e.targetValue ?: "") })
                }
            }
            p(cls("help")) { text("ZIPの内容:") }
            el("pre", cls("tree")) {
                text("diary_export_YYYYMMDD_YYYYMMDD.zip\n├── 20240101.txt\n├── 20240315.txt\n└── images/\n    ├── 20240101/\n    │   └── photo.jpg\n    └── 20240315/\n        └── photo.png")
            }
            el("a", cls("btn", "btn-primary", "btn-lg", "download"), attr("download", ""),
                attr("href") { Location.build("/api/export", listOf("from" to from(), "to" to to())) }) { text("ZIPをダウンロード") }
        }
    }
}
