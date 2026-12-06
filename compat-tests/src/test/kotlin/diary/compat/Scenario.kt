package diary.compat

/**
 * One request of the compatibility scenario. `${today}` and `${tomorrow}` (JST) in the target and body
 * are filled in when the step runs, so the golden data stays valid on later days.
 */
class Step(
    val name: String,
    val method: String,
    val target: String,
    val body: ByteArray? = null,
    val headers: List<Pair<String, String>> = emptyList(),
    /** Sent instead of a request built from the fields above (malformed requests). */
    val raw: String? = null,
    /** Remembers the response's `data.filename` under this name, for `${name}` in later steps. */
    val capture: String? = null,
) {
    fun bytes(dates: Dates): ByteArray {
        raw?.let { return dates.fill(it).encodeToByteArray() }
        val b = body?.let { dates.fill(it) }
        val head = StringBuilder()
        head.append(method).append(' ').append(dates.fill(target)).append(" HTTP/1.1\r\n")
        head.append("Host: 127.0.0.1\r\n")
        for ((k, v) in headers) head.append(k).append(": ").append(v).append("\r\n")
        if (b != null && headers.none { it.first.equals("Transfer-Encoding", true) }) head.append("Content-Length: ").append(b.size).append("\r\n")
        head.append("Connection: close\r\n\r\n")
        return head.toString().encodeToByteArray() + (b ?: ByteArray(0))
    }
}

/** Today and tomorrow in JST, as `yyyy-MM-dd`, and values captured from earlier responses. */
class Dates(val today: String, val tomorrow: String) {
    val vars = HashMap<String, String>()

    fun fill(s: String): String {
        var r = s.replace("\${today}", today).replace("\${tomorrow}", tomorrow)
        for ((k, v) in vars) r = r.replace("\${$k}", v)
        return r
    }

    /** Captures `data.filename` of a JSON response for [step]. */
    fun capture(step: Step, body: ByteArray) {
        val name = step.capture ?: return
        Regex("\"filename\":\"([^\"]+)\"").find(body.decodeToString())?.let { vars[name] = it.groupValues[1] }
    }

    /** Replaces the placeholders in UTF-8 bytes (the bodies may hold invalid UTF-8 on purpose). */
    fun fill(b: ByteArray): ByteArray {
        val marker = "\${".encodeToByteArray()
        if (!contains(b, marker)) return b
        return fill(b.decodeToString()).encodeToByteArray()
    }

    private fun contains(b: ByteArray, p: ByteArray): Boolean =
        (0..b.size - p.size).any { i -> p.indices.all { b[i + it] == p[it] } }

    companion object {
        fun now(): Dates {
            val jst = java.time.OffsetDateTime.now(java.time.ZoneOffset.ofHours(9)).toLocalDate()
            return Dates(jst.toString(), jst.plusDays(1).toString())
        }
    }
}

private fun json(s: String) = s.encodeToByteArray()

private fun post(name: String, body: String) = Step(name, "POST", "/api/entries", json(body))
private fun postBytes(name: String, body: ByteArray) = Step(name, "POST", "/api/entries", body)
private fun put(name: String, date: String, body: String) = Step(name, "PUT", "/api/entries/$date", json(body))
private fun get(name: String, target: String) = Step(name, "GET", target)

/**
 * The scenario (PLAN.md 1.5). It runs top to bottom against an empty database, so ids and results
 * depend on the order. Steps that the Kotlin version answers differently on purpose are listed in
 * [CompatTest.allowedDifferences]; they come last when they would change the data.
 */
val SCENARIO: List<Step> = buildList {
    // --- empty list, both spellings of the collection path ---
    add(get("list-empty", "/api/entries"))
    add(get("list-empty-slash", "/api/entries/"))

    // --- create ---
    add(post("create-ok", """{"date":"2024-03-15","body":"最初の日記"}"""))
    add(post("create-ok-trim", "{\"date\":\"2024-03-16\",\"body\":\"  前後に空白  \\n\\t\"}"))
    add(post("create-long", """{"date":"2024-03-17","body":"${"あ".repeat(150)}"}"""))
    add(post("create-emoji-at-boundary", """{"date":"2024-03-18","body":"${"あ".repeat(99)}😀${"い".repeat(5)}"}"""))
    add(post("create-unicode-spaces", "{\"date\":\"2024-03-19\",\"body\":\"\\u3000\\u00a0\\u0085全角空白\\u2003\\u3000\"}"))
    add(post("create-zero-width-space", "{\"date\":\"2024-03-20\",\"body\":\"\\u200bゼロ幅\\u200b\"}"))
    add(post("create-html-escapes", "{\"date\":\"2024-03-21\",\"body\":\"<b>&amp;</b> \\u2028\\u2029 \\\"q\\\" \\\\ \\u0001\"}"))
    add(post("create-search-target", """{"date":"2024-03-22","body":"ABC abc 100% a_b x%y"}"""))
    add(post("create-path-like", """{"date":"2024-03-23","body":"検索用 aXb"}"""))
    add(post("create-today", """{"date":"${'$'}{today}","body":"今日"}"""))
    add(post("create-duplicate", """{"date":"2024-03-15","body":"重複"}"""))
    add(post("create-future", """{"date":"${'$'}{tomorrow}","body":"明日"}"""))
    add(post("create-far-future", """{"date":"2099-12-31","body":"未来"}"""))
    add(post("create-year-zero", """{"date":"0000-01-01","body":"西暦0年"}"""))
    add(post("create-leap-day", """{"date":"2024-02-29","body":"閏日"}"""))
    for ((i, d) in listOf(
        "2024/03/15", "20240315", "", "2024-02-30", "2023-02-29", "2024-13-01", "2024-00-10", "2024-01-00",
        "2024-1-01", " 2024-01-01", "2024-01-01 ", "2024-01-01T00:00:00", "１２３４-01-01", "-024-01-01", "+024-01-01", "2024-01-32",
    ).withIndex()) {
        add(post("create-invalid-date-$i", """{"date":"$d","body":"x"}"""))
    }
    add(post("create-missing-date", """{"body":"日付なし"}"""))
    add(post("create-null", "null"))

    // --- JSON quirks of Go's decoder ---
    add(post("json-case-insensitive-keys", """{"DATE":"2024-04-01","Body":"大文字のキー"}"""))
    add(post("json-trailing-data", """{"date":"2024-04-02","body":"後ろにゴミ"} trailing {"""))
    add(post("json-unknown-keys", """{"date":"2024-04-03","body":"不明なキー","extra":[1,{"a":null}]}"""))
    add(post("json-null-body", """{"date":"2024-04-04","body":null}"""))
    add(post("json-duplicate-keys", """{"date":"2099-01-01","body":"a","date":"2024-04-05","body":"後勝ち"}"""))
    add(post("json-kelvin-and-long-s", "{\"date\":\"2024-04-06\",\"boDy\":\"x\",\"body\":\"先\",\"BODY\":\"後\"}"))
    add(postBytes("json-invalid-utf8-in-string", byteArrayOf(*json("""{"date":"2024-04-07","body":"a"""), 0xff.toByte(), 0xe3.toByte(), 0x81.toByte(), *json("""b"}"""))))
    add(post("json-escaped-surrogates", "{\"date\":\"2024-04-08\",\"body\":\"\\ud83d\\ude00 \\ud800 \\udc00x\"}"))

    // --- JSON errors ---
    for ((i, b) in listOf(
        "", "   \n", "{", "x", "{\"date\"", "{\"date\":", "{\"date\":\"2024", "[", "[1,", "tru", "nul",
        "{\"date\":1}", "{\"date\":\"2024-01-01\",\"body\":2}", "{\"date\":true}", "{\"date\":{\"a\":1}}", "{\"date\":[1]}",
        "[]", "\"s\"", "123", "true", "{\"date\":-1.5e3}",
        "{\"date\":\"2024-03-23\",\"body\":\"a\",}", "{'date':1}", "{\"date\" 1}", "{\"date\":1 \"x\"}", "[1 2]",
        "{\"date\":tru}", "{\"date\":nulx}", "{\"date\":fals}", "{\"a\":01}", "{\"a\":1.}", "{\"a\":1.x}", "{\"a\":1e}", "{\"a\":1e+}",
        "{\"a\":-}", "{\"a\":-x}", "{\"a\":\"\\x\"}", "{\"a\":\"\\u12g4\"}", "{\"a\":\"\t\"}", "{\"a\":\"\n\"}",
        "{\"date\":1,\"body\":true}", "{\"body\":true,\"date\":1}", "{\"date\":\"x\",\"date\":1}",
        "{\"a\":\"\u007f\"}", "\u00e9", "{\"a\":1}\u0000", "{\"a\" : [1, {\"b\": ]}",
    ).withIndex()) {
        add(post("json-error-$i", b))
    }
    add(postBytes("json-error-invalid-utf8-start", byteArrayOf(0xe3.toByte(), 0x81.toByte(), 0x82.toByte())))
    add(postBytes("json-error-control-byte", byteArrayOf(0x01)))
    add(postBytes("json-error-latin1-byte", byteArrayOf(0xa0.toByte())))
    add(postBytes("json-error-soft-hyphen-byte", byteArrayOf('{'.code.toByte(), 0xad.toByte())))
    add(postBytes("json-error-c1-byte", byteArrayOf('['.code.toByte(), 0x85.toByte())))
    add(post("json-error-deep", "[".repeat(10_001) + "]".repeat(10_001)))
    add(post("json-ok-depth-limit", "{\"date\":\"2024-04-09\",\"body\":\"深い\",\"x\":" + "[".repeat(9_999) + "]".repeat(9_999) + "}"))

    // --- read ---
    add(get("get-ok", "/api/entries/2024-03-15"))
    add(get("get-today", "/api/entries/\${today}"))
    add(get("get-escapes", "/api/entries/2024-03-21"))
    add(get("get-invalid-utf8", "/api/entries/2024-04-07"))
    add(get("get-not-found", "/api/entries/2024-01-01"))
    add(get("get-invalid-format", "/api/entries/abc"))
    add(get("get-encoded-japanese", "/api/entries/%E6%97%A5%E6%9C%AC"))
    add(get("get-year-zero", "/api/entries/0000-01-01"))

    // --- update and optimistic locking ---
    add(put("update-ok", "2024-03-15", """{"body":"更新した","version":1}"""))
    add(put("update-stale-version", "2024-03-15", """{"body":"古い版から","version":1}"""))
    add(put("update-missing-version", "2024-03-15", """{"body":"版なし"}"""))
    add(put("update-ok-2", "2024-03-15", """{"body":"もう一度","version":2}"""))
    add(get("get-after-update", "/api/entries/2024-03-15"))
    add(put("update-not-found", "2024-01-01", """{"body":"x","version":1}"""))
    add(put("update-invalid-date", "abc", """{"body":"x","version":1}"""))
    add(put("update-long-s-key", "2024-03-16", "{\"body\":\"ſ のキー\",\"verſion\":1}"))
    add(put("update-duplicate-version-keys", "2024-03-17", """{"body":"x","version":5,"VERSION":1}"""))
    add(put("update-negative-version", "2024-03-18", """{"body":"x","version":-1}"""))
    add(put("update-empty-body", "2024-03-18", """{"body":"","version":1}"""))
    add(put("update-null", "2024-03-19", "null"))
    for ((i, b) in listOf(
        "{\"version\":\"1\"}", "{\"version\":1.5}", "{\"version\":1e2}", "{\"version\":1.0}", "{\"version\":99999999999999999999}",
        "{\"version\":-9223372036854775809}", "{\"version\":true}", "{\"version\":[1]}", "{\"version\":{}}", "{\"body\":1,\"version\":\"x\"}",
        "{\"version\":-0}", "", "{",
    ).withIndex()) {
        add(put("update-json-$i", "2024-03-20", b))
    }
    add(put("update-max-version", "2024-03-21", """{"body":"x","version":9223372036854775807}"""))

    // --- list, paging and search ---
    add(get("list-all", "/api/entries?page_size=100"))
    add(get("list-default-page", "/api/entries"))
    add(get("list-page-2", "/api/entries?page=2&page_size=3"))
    add(get("list-page-beyond", "/api/entries?page=50&page_size=3"))
    for ((i, q) in listOf(
        "page=abc", "page=-1", "page=0", "page=+2&page_size=+2", "page=%202", "page=2.0", "page=99999999999999999999",
        "page=-99999999999999999999", "page_size=0", "page_size=-5", "page_size=99999999999999999999&page=2", "page_size=1&page=9223372036854775807",
        "page=2&page=3&page_size=2", "page_size=1;page=2", "page=0x10", "page=1_0",
    ).withIndex()) {
        add(get("list-paging-$i", "/api/entries?$q"))
    }
    for ((i, q) in listOf(
        "q=%E6%97%A5%E8%A8%98", "q=abc", "q=ABC", "q=%25", "q=%5F", "q=a_b", "q=a%25y", "q=100%25", "q=", "q=%E3%81%82%E3%81%82%E3%81%82",
        "q=+", "q=%20", "q=a+b", "q=%ZZ", "q=%E6%97%A5%E8%A8%98&page_size=1", "q=aXb", "q=%C3%A9",
        "from=2024-03-17", "to=2024-03-16", "from=2024-03-16&to=2024-03-18", "from=2024-03-18&to=2024-03-16",
        "from=abc", "to=0", "from=2024-03&to=2024-03-2", "q=a&from=2024-03-22&to=2024-03-22",
    ).withIndex()) {
        add(get("list-search-$i", "/api/entries?$q"))
    }

    // --- images ---
    val png = image("png")
    val jpg = image("jpg")
    add(upload("img-upload-missing-entry", "1999-01-01", multipart("image", "a.png", png)))
    add(Step("img-not-multipart", "POST", "/api/entries/2024-03-15/images", json("{}"), listOf("Content-Type" to "application/json")))
    add(Step("img-no-content-type", "POST", "/api/entries/2024-03-15/images", json("garbage")))
    add(upload("img-bad-boundary", "2024-03-15", "--other\r\n\r\nx\r\n--other--\r\n".encodeToByteArray()))
    add(upload("img-wrong-field", "2024-03-15", multipart("file", "a.png", png)))
    add(upload("img-no-filename", "2024-03-15", multipart("image", null, png)))
    add(upload("img-empty-filename", "2024-03-15", multipart("image", "", png)))
    add(upload("img-bad-ext", "2024-03-15", multipart("image", "a.txt", png)))
    add(upload("img-no-ext", "2024-03-15", multipart("image", "photo", png)))
    add(upload("img-svg", "2024-03-15", multipart("image", "a.svg", "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".encodeToByteArray())))
    add(upload("img-upload-png", "2024-03-15", multipart("image", "a.png", png), capture = "img1"))
    add(upload("img-upload-jpg-upper", "2024-03-15", multipart("image", "B.JPG", jpg), capture = "img2"))
    add(upload("img-upload-path", "2024-03-15", multipart("image", "dir/sub/c.png", png)))
    add(upload("img-upload-rfc2231", "2024-03-15", multipart("image", null, png, "form-data; name=\"image\"; filename*=UTF-8''%E5%86%99%E7%9C%9F.png")))
    add(upload("img-upload-other-entry", "2024-03-16", multipart("image", "d.jpeg", jpg)))
    add(get("img-get-entry", "/api/entries/2024-03-15"))
    add(get("img-list", "/api/entries?page_size=3"))
    add(get("img-serve-png", "/data/images/\${img1}"))
    add(get("img-serve-jpg", "/data/images/\${img2}"))
    add(get("img-serve-missing", "/data/images/00000000-0000-4000-8000-000000000000.png"))
    add(Step("img-delete-bad-id", "DELETE", "/api/images/abc"))
    add(Step("img-delete-overflow", "DELETE", "/api/images/99999999999999999999"))
    add(Step("img-delete-missing", "DELETE", "/api/images/999"))
    add(Step("img-delete-ok", "DELETE", "/api/images/1"))
    add(Step("img-delete-again", "DELETE", "/api/images/1"))
    add(get("img-serve-deleted", "/data/images/\${img1}"))
    add(get("img-get-after-delete", "/api/entries/2024-03-15"))
    add(get("img-dir-listing", "/data/images/"))

    // --- import and export ---
    add(get("export-single", "/api/entries/2024-03-15/export"))
    add(get("export-single-missing", "/api/entries/1999-01-01/export"))
    add(importText("import-text-ok", "20230101.txt", "インポートした本文\n二行目"))
    add(importText("import-text-exists", "20230101.txt", "二回目"))
    add(importText("import-text-overwrite", "20230101.txt", "上書き", overwrite = "true"))
    add(importText("import-text-overwrite-query", "20230101.txt", "クエリで上書き", query = "?overwrite=true"))
    add(importText("import-text-overwrite-false", "20230101.txt", "上書きしない", overwrite = "false", query = "?overwrite=true"))
    add(importText("import-text-path", "dir/sub/20230102.txt", "パス付き"))
    add(importText("import-text-year-zero", "00000202.txt", "西暦0年"))
    add(importText("import-text-future", "20990303.txt", "未来"))
    for ((i, n) in listOf("20230101.TXT", "2023011.txt", "20231301.txt", "note.txt", "20230101.md", "20230101").withIndex()) {
        add(importText("import-text-bad-name-$i", n, "x"))
    }
    add(Step("import-text-not-multipart", "POST", "/api/import", json("{}"), listOf("Content-Type" to "application/json")))
    add(Step("import-text-no-file", "POST", "/api/import", multipart("other", "20230104.txt", json("x")), listOf("Content-Type" to "multipart/form-data; boundary=$BOUNDARY")))
    add(Step("import-text-invalid-utf8", "POST", "/api/import", multipart("file", "20230105.txt", byteArrayOf(0x61, 0xFF.toByte(), 0x62)), listOf("Content-Type" to "multipart/form-data; boundary=$BOUNDARY")))
    add(importText("import-text-too-large", "20230106.txt", "x".repeat(10 * 1024 * 1024)))
    add(importZip("import-zip-ok", "backup.zip", zipOf(
        "20230201.txt" to json("ZIPから一"), "dir/20230202.txt" to json("ZIPから二"), "20240315.txt" to json("既存なので飛ばす"),
        ".DS_Store" to ByteArray(3), "__MACOSX/._20230201.txt" to ByteArray(3), "note.md" to json("無視"),
    )))
    add(importZip("import-zip-upper-name", "BACKUP.ZIP", zipOf("20230203.txt" to json("大文字の名前"))))
    add(importZip("import-zip-not-zip-name", "backup.tar", zipOf("20230204.txt" to json("x"))))
    add(importZip("import-zip-invalid", "backup.zip", json("this is not a zip archive")))
    add(Step("import-zip-no-file", "POST", "/api/import/zip", multipart("other", "a.zip", ByteArray(1)), listOf("Content-Type" to "multipart/form-data; boundary=$BOUNDARY")))
    add(Step("import-zip-not-multipart", "POST", "/api/import/zip", json("{}"), listOf("Content-Type" to "application/json")))
    add(get("export-range", "/api/export?from=2023-01-01&to=2023-12-31"))
    add(get("export-empty-range", "/api/export?from=2030-01-01&to=2030-12-31"))
    add(get("export-to-only", "/api/export?to=2023-02-01"))
    // Two images with the same name on one day: Go writes the ZIP entry name twice, this version adds " (2)".
    add(upload("export-dup-upload-1", "2023-02-01", multipart("image", "same.png", png)))
    add(upload("export-dup-upload-2", "2023-02-01", multipart("image", "same.png", png)))
    add(get("export-duplicate-image-names", "/api/export?from=2023-02-01&to=2023-02-01"))

    // --- delete ---
    add(Step("delete-ok", "DELETE", "/api/entries/2024-03-23"))
    add(Step("delete-again", "DELETE", "/api/entries/2024-03-23"))
    add(get("get-deleted", "/api/entries/2024-03-23"))
    add(Step("delete-not-found", "DELETE", "/api/entries/1999-01-01"))
    add(Step("delete-invalid-date", "DELETE", "/api/entries/abc"))
    add(Step("delete-entry-with-image", "DELETE", "/api/entries/2024-03-16"))
    add(get("list-after-delete", "/api/entries?page_size=100"))

    // --- routing and the HTTP layer ---
    add(get("route-unknown-api", "/api/nope"))
    add(get("route-trailing-slash", "/api/entries/2024-03-15/"))
    add(get("route-too-deep", "/api/entries/2024-03-15/x"))
    add(Step("route-method-collection", "DELETE", "/api/entries"))
    add(Step("route-method-item", "PATCH", "/api/entries/2024-03-15"))
    add(Step("route-method-put-collection", "PUT", "/api/entries/", json("{}")))
    add(Step("route-head-item", "HEAD", "/api/entries/2024-03-15"))
    add(Step("route-options", "OPTIONS", "/api/entries"))
    add(post("route-post-slash-ok", """{"date":"2024-05-01","body":"末尾のスラッシュ"}""").let { Step(it.name, it.method, "/api/entries/", it.body) })
    add(Step("http-bad-request-line", "", "", raw = "GARBAGE\r\n\r\n"))
    add(Step("http-missing-host", "", "", raw = "GET /api/entries HTTP/1.1\r\nConnection: close\r\n\r\n"))
    add(Step("http-bad-version", "", "", raw = "GET /api/entries HTTP/9.9\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"))
    add(Step("http-bad-header", "", "", raw = "GET /api/entries HTTP/1.1\r\nHost: 127.0.0.1\r\nNo colon here\r\nConnection: close\r\n\r\n"))
    add(Step("http-two-content-lengths", "", "", raw = "POST /api/entries HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2\r\nContent-Length: 3\r\nConnection: close\r\n\r\n{}"))
    add(get("http-raw-utf8-in-target", "/api/entries?q=日記"))
    add(Step("http-bad-content-length", "", "", raw = "POST /api/entries HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: x\r\nConnection: close\r\n\r\n{}"))

    // --- intended differences that change data: last ---
    // A text under images/: Go imports it by its file name; this version leaves images/ to images (PLAN.md 2.6).
    add(importZip("import-zip-text-under-images", "backup.zip", zipOf("images/20230301.txt" to json("画像の下"), "images/20230302/a.png" to png)))
    // Accepted by both (only the stored bytes differ), so it comes before the uploads only Go accepts.
    add(upload("img-with-location", "2024-03-15", multipart("image", "gps.jpg", withLocation(jpg)), capture = "gps"))
    add(get("img-serve-with-location", "/data/images/\${gps}"))
    add(upload("img-content-mismatch", "2024-03-15", multipart("image", "x.jpg", png)))
    add(upload("img-too-large", "2024-03-15", multipart("image", "big.png", png + ByteArray(21 * 1024 * 1024))))
    val chunked = "{\"date\":\"2024-06-01\",\"body\":\"chunked\"}"
    add(Step(
        "http-chunked-body", "POST", "/api/entries",
        json(chunked.length.toString(16) + "\r\n" + chunked + "\r\n0\r\n\r\n"),
        headers = listOf("Transfer-Encoding" to "chunked"),
    ))
}

private fun upload(name: String, date: String, body: ByteArray, capture: String? = null) =
    Step(name, "POST", "/api/entries/$date/images", body, listOf("Content-Type" to "multipart/form-data; boundary=$BOUNDARY"), capture = capture)

private const val BOUNDARY = "----compatBoundary1234"

private fun multipart(field: String, filename: String?, data: ByteArray, disposition: String? = null): ByteArray {
    val d = disposition ?: ("form-data; name=\"$field\"" + (filename?.let { "; filename=\"$it\"" } ?: ""))
    return "--$BOUNDARY\r\nContent-Disposition: $d\r\nContent-Type: application/octet-stream\r\n\r\n".encodeToByteArray() +
        data + "\r\n--$BOUNDARY--\r\n".encodeToByteArray()
}

/** A small image made with ImageIO (deterministic for the same JDK, so the Go recording and this run send the same bytes). */
private fun image(format: String): ByteArray {
    val img = java.awt.image.BufferedImage(8, 6, java.awt.image.BufferedImage.TYPE_INT_RGB)
    for (x in 0 until 8) for (y in 0 until 6) img.setRGB(x, y, (x * 30 shl 16) or (y * 40 shl 8))
    return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, format, it) }.toByteArray()
}

/** The JPEG with an EXIF block naming a place, as a phone would write it. */
private fun withLocation(jpeg: ByteArray): ByteArray {
    val body = "Exif\u0000\u0000MM\u0000*\u0000\u0000\u0000\u0008\u0000\u0000\u0000\u0000\u0000\u0000GPS 35.6895N 139.6917E".encodeToByteArray()
    val len = body.size + 2
    return jpeg.copyOfRange(0, 2) + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + body + jpeg.copyOfRange(2, jpeg.size)
}

private fun importText(name: String, filename: String, text: String, overwrite: String? = null, query: String = ""): Step {
    var body = multipart("file", filename, text.encodeToByteArray())
    if (overwrite != null) {
        // A second part before the closing delimiter.
        val close = "--$BOUNDARY--\r\n".encodeToByteArray()
        body = body.copyOf(body.size - close.size) +
            "--$BOUNDARY\r\nContent-Disposition: form-data; name=\"overwrite\"\r\n\r\n$overwrite\r\n".encodeToByteArray() + close
    }
    return Step(name, "POST", "/api/import$query", body, listOf("Content-Type" to "multipart/form-data; boundary=$BOUNDARY"))
}

private fun importZip(name: String, filename: String, zip: ByteArray) =
    Step(name, "POST", "/api/import/zip", multipart("file", filename, zip), listOf("Content-Type" to "multipart/form-data; boundary=$BOUNDARY"))

/** A ZIP made with the JDK (deflated, like most tools make them). */
private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    java.util.zip.ZipOutputStream(out).use { z -> for ((n, d) in entries) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(d); z.closeEntry() } }
    return out.toByteArray()
}
