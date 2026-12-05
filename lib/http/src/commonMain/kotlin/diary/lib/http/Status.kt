package diary.lib.http

/** Status codes the server sends, with RFC 9110 reason phrases (Go uses the same text). */
object HttpStatus {
    const val CONTINUE = 100
    const val OK = 200
    const val CREATED = 201
    const val NO_CONTENT = 204
    const val NOT_MODIFIED = 304
    const val BAD_REQUEST = 400
    const val UNAUTHORIZED = 401
    const val FORBIDDEN = 403
    const val NOT_FOUND = 404
    const val METHOD_NOT_ALLOWED = 405
    const val REQUEST_TIMEOUT = 408
    const val CONFLICT = 409
    const val LENGTH_REQUIRED = 411
    const val PAYLOAD_TOO_LARGE = 413
    const val URI_TOO_LONG = 414
    const val EXPECTATION_FAILED = 417
    const val TOO_MANY_REQUESTS = 429
    const val HEADER_FIELDS_TOO_LARGE = 431
    const val INTERNAL_SERVER_ERROR = 500
    const val NOT_IMPLEMENTED = 501
    const val SERVICE_UNAVAILABLE = 503
    const val HTTP_VERSION_NOT_SUPPORTED = 505

    fun reason(code: Int): String = when (code) {
        100 -> "Continue"
        200 -> "OK"
        201 -> "Created"
        204 -> "No Content"
        206 -> "Partial Content"
        301 -> "Moved Permanently"
        302 -> "Found"
        303 -> "See Other"
        304 -> "Not Modified"
        307 -> "Temporary Redirect"
        308 -> "Permanent Redirect"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        408 -> "Request Timeout"
        409 -> "Conflict"
        411 -> "Length Required"
        413 -> "Request Entity Too Large" // Go's text for 413
        414 -> "Request URI Too Long"     // Go's text for 414
        415 -> "Unsupported Media Type"
        417 -> "Expectation Failed"
        422 -> "Unprocessable Entity"
        429 -> "Too Many Requests"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        501 -> "Not Implemented"
        503 -> "Service Unavailable"
        505 -> "HTTP Version Not Supported"
        else -> ""
    }
}
