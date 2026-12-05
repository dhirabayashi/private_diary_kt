package diary.lib.db.sql

import diary.lib.db.SqlSyntaxException

enum class TokenKind {
    /** Unquoted identifier or keyword (keywords are recognised by the parser, case-insensitively). */
    WORD,
    /** `"quoted"` identifier: never a keyword. */
    QUOTED,
    STRING,
    BLOB,
    INTEGER,
    /** `?` */
    PARAM,
    /** `:name`; [Token.text] is the name. */
    NAMED_PARAM,
    /** Operators and punctuation; [Token.text] is the symbol. */
    SYMBOL,
    EOF,
}

class Token(val kind: TokenKind, val text: String, val pos: Int) {
    override fun toString() = when (kind) {
        TokenKind.EOF -> "end of input"
        TokenKind.STRING -> "'$text'"
        TokenKind.QUOTED -> "\"$text\""
        TokenKind.NAMED_PARAM -> ":$text"
        else -> "'$text'"
    }
}

/**
 * Splits SQL text into tokens. Comments (`-- …` and `/* … */`) and whitespace are skipped.
 * Floating-point literals are rejected here: the DB has no floating-point type (PLAN.md 2.3).
 */
class Lexer(private val sql: String) {
    private var i = 0

    fun tokenize(): List<Token> {
        val out = ArrayList<Token>()
        while (true) {
            val t = next()
            out += t
            if (t.kind == TokenKind.EOF) return out
        }
    }

    private fun fail(msg: String, at: Int = i): Nothing = throw SqlSyntaxException(msg, at)

    private fun skipSpaceAndComments() {
        while (i < sql.length) {
            val c = sql[i]
            when {
                c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C' -> i++
                c == '-' && i + 1 < sql.length && sql[i + 1] == '-' -> {
                    while (i < sql.length && sql[i] != '\n') i++
                }
                c == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> {
                    val start = i
                    val end = sql.indexOf("*/", i + 2)
                    if (end < 0) fail("unterminated comment", start)
                    i = end + 2
                }
                else -> return
            }
        }
    }

    private fun next(): Token {
        skipSpaceAndComments()
        if (i >= sql.length) return Token(TokenKind.EOF, "", i)
        val start = i
        val c = sql[i]
        return when {
            (c == 'x' || c == 'X') && i + 1 < sql.length && sql[i + 1] == '\'' -> {
                i++
                val hex = quoted('\'')
                if (hex.length % 2 != 0 || hex.any { hexValue(it) < 0 }) fail("malformed blob literal", start)
                Token(TokenKind.BLOB, hex, start)
            }
            isIdentStart(c) -> {
                while (i < sql.length && isIdentPart(sql[i])) i++
                Token(TokenKind.WORD, sql.substring(start, i), start)
            }
            c in '0'..'9' -> {
                while (i < sql.length && sql[i] in '0'..'9') i++
                if (i < sql.length && (sql[i] == '.' || sql[i] == 'e' || sql[i] == 'E')) {
                    fail("floating-point numbers are not supported", start)
                }
                if (i < sql.length && isIdentPart(sql[i])) fail("malformed number", start)
                Token(TokenKind.INTEGER, sql.substring(start, i), start)
            }
            c == '.' && i + 1 < sql.length && sql[i + 1] in '0'..'9' -> fail("floating-point numbers are not supported")
            c == '\'' -> Token(TokenKind.STRING, quoted('\''), start)
            c == '"' -> {
                val name = quoted('"')
                if (name.isEmpty()) fail("empty identifier", start)
                Token(TokenKind.QUOTED, name, start)
            }
            c == '?' -> {
                i++
                if (i < sql.length && sql[i] in '0'..'9') fail("numbered parameters (?NNN) are not supported", start)
                Token(TokenKind.PARAM, "?", start)
            }
            c == ':' -> {
                i++
                val nameStart = i
                while (i < sql.length && isIdentPart(sql[i])) i++
                if (i == nameStart) fail("parameter name expected after ':'", start)
                Token(TokenKind.NAMED_PARAM, sql.substring(nameStart, i), start)
            }
            else -> symbol(start)
        }
    }

    private fun symbol(start: Int): Token {
        val two = if (i + 1 < sql.length) sql.substring(i, i + 2) else ""
        if (two in TWO_CHAR) {
            i += 2
            return Token(TokenKind.SYMBOL, two, start)
        }
        val c = sql[i]
        if (c in ONE_CHAR) {
            i++
            return Token(TokenKind.SYMBOL, c.toString(), start)
        }
        fail("unexpected character '${c}'")
    }

    /** Reads a literal quoted with [q], where a doubled quote stands for one. */
    private fun quoted(q: Char): String {
        val start = i
        i++
        val sb = StringBuilder()
        while (true) {
            if (i >= sql.length) fail(if (q == '\'') "unterminated string literal" else "unterminated quoted identifier", start)
            val c = sql[i]
            if (c == q) {
                if (i + 1 < sql.length && sql[i + 1] == q) {
                    sb.append(q); i += 2; continue
                }
                i++
                return sb.toString()
            }
            sb.append(c)
            i++
        }
    }

    companion object {
        private val TWO_CHAR = setOf("<=", ">=", "<>", "!=", "==", "||")
        private const val ONE_CHAR = "=<>+-*/%(),;."

        fun isIdentStart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '_'
        fun isIdentPart(c: Char) = isIdentStart(c) || c in '0'..'9' || c == '$'

        fun hexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        /**
         * True if [sql] ends a statement: the last token is `;` outside strings, quoted names and comments.
         * The SQL shell uses this to know when to run what has been typed.
         */
        fun endsStatement(sql: String): Boolean = try {
            val tokens = Lexer(sql).tokenize()
            tokens.size >= 2 && tokens[tokens.size - 2].let { it.kind == TokenKind.SYMBOL && it.text == ";" }
        } catch (_: SqlSyntaxException) {
            // Unterminated string or comment: keep reading. Other errors: let the parser report them.
            val trimmed = sql.trimEnd()
            trimmed.endsWith(";") && !hasOpenQuoteOrComment(sql)
        }

        private fun hasOpenQuoteOrComment(sql: String): Boolean {
            var i = 0
            while (i < sql.length) {
                val c = sql[i]
                when {
                    c == '\'' || c == '"' -> {
                        i++
                        while (true) {
                            if (i >= sql.length) return true
                            if (sql[i] == c) {
                                if (i + 1 < sql.length && sql[i + 1] == c) { i += 2; continue }
                                break
                            }
                            i++
                        }
                        i++
                    }
                    c == '-' && i + 1 < sql.length && sql[i + 1] == '-' -> {
                        while (i < sql.length && sql[i] != '\n') i++
                        if (i >= sql.length) return true
                    }
                    c == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> {
                        val end = sql.indexOf("*/", i + 2)
                        if (end < 0) return true
                        i = end + 2
                    }
                    else -> i++
                }
            }
            return false
        }
    }
}
