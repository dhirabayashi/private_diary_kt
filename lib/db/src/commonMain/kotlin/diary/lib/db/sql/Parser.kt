package diary.lib.db.sql

import diary.lib.db.SqlSyntaxException
import diary.lib.db.SqlType
import diary.lib.db.SqlValue

/** A parsed statement and the number of distinct placeholders it uses. */
class ParsedStatement(val statement: Statement, val parameterCount: Int, val parameterNames: Map<String, Int>)

/**
 * Recursive-descent SQL parser (PLAN.md 2.3 lists what it accepts). Operator precedence
 * follows SQLite, lowest first: OR, AND, NOT, equality (= <> IS LIKE BETWEEN), comparison (< <= > >=),
 * + -, * / %, ||, unary - +.
 */
class Parser private constructor(private val sql: String) {
    private val tokens = Lexer(sql).tokenize()
    private var p = 0
    private var positional = 0
    private val named = LinkedHashMap<String, Int>()
    private var usedPositional = false

    companion object {
        /** Parses exactly one statement (a trailing `;` is allowed). */
        fun parse(sql: String): ParsedStatement {
            val parser = Parser(sql)
            val stmt = parser.statement()
            parser.accept(";")
            parser.expectEnd()
            return ParsedStatement(stmt, parser.paramCount(), parser.named.toMap())
        }

        /** Parses `;`-separated statements, each with its own placeholder numbering. */
        fun parseScript(sql: String): List<ParsedStatement> {
            val parser = Parser(sql)
            val out = ArrayList<ParsedStatement>()
            while (true) {
                while (parser.accept(";")) {}
                if (parser.peek.kind == TokenKind.EOF) return out
                parser.positional = 0
                parser.named.clear()
                parser.usedPositional = false
                val stmt = parser.statement()
                out += ParsedStatement(stmt, parser.paramCount(), parser.named.toMap())
                if (parser.peek.kind != TokenKind.EOF) parser.expect(";")
            }
        }

        /** Parses one expression (DEFAULT and CHECK clauses stored in the catalog). */
        fun parseExpression(sql: String): Expr {
            val parser = Parser(sql)
            val e = parser.expr()
            parser.expectEnd()
            return e
        }

        /** Words that cannot be used as unquoted names, because the grammar would be ambiguous. */
        val RESERVED = setOf(
            "add", "all", "alter", "and", "as", "between", "by", "check", "constraint", "create", "default",
            "delete", "distinct", "drop", "escape", "exists", "explain", "foreign", "from", "group", "having",
            "in", "index", "insert", "into", "is", "join", "like", "limit", "not", "null", "offset", "on",
            "or", "order", "pragma", "primary", "references", "returning", "select", "set", "table", "true",
            "false", "union", "unique", "update", "values", "where",
        )

        private const val MAX_NESTING = 32

        /** Words that go on with a query, also after an output without an alias. Not [RESERVED], for the same reason as [JOIN_WORDS]. */
        private val SET_WORDS = setOf("intersect", "except")

        /**
         * Words that go on with a FROM clause, so they are not an alias without AS. They are not
         * [RESERVED]: the catalog stores names unquoted unless they are, so a DB with a column
         * called `left` could no longer be opened.
         */
        private val JOIN_WORDS = SET_WORDS + setOf("cross", "full", "inner", "left", "natural", "outer", "right", "using")
    }

    private fun paramCount() = if (usedPositional) positional else named.size

    // --- token helpers ---

    private val peek: Token get() = tokens[p]

    private fun fail(msg: String, at: Token = peek): Nothing = throw SqlSyntaxException(msg, at.pos)

    private fun isWord(word: String, t: Token = peek) = t.kind == TokenKind.WORD && t.text.equals(word, ignoreCase = true)

    private fun isSymbol(s: String, t: Token = peek) = t.kind == TokenKind.SYMBOL && t.text == s

    private fun accept(s: String): Boolean {
        val t = peek
        val ok = if (s[0].isLetter()) isWord(s, t) else isSymbol(s, t)
        if (ok) p++
        return ok
    }

    private fun expect(s: String): Token {
        val t = peek
        if (!accept(s)) fail("expected ${if (s[0].isLetter()) s.uppercase() else "'$s'"} but found $t")
        return t
    }

    private fun expectEnd() {
        if (peek.kind != TokenKind.EOF) fail("unexpected $peek")
    }

    private fun identifier(what: String = "name"): String {
        val t = peek
        return when {
            t.kind == TokenKind.QUOTED -> { p++; t.text }
            t.kind == TokenKind.WORD && t.text.lowercase() !in RESERVED -> { p++; t.text }
            t.kind == TokenKind.WORD -> fail("'${t.text}' is a reserved word; quote it to use it as a $what")
            else -> fail("expected $what but found $t")
        }
    }

    private fun <T> commaList(item: () -> T): List<T> {
        val out = arrayListOf(item())
        while (accept(",")) out += item()
        return out
    }

    // --- statements ---

    private fun statement(): Statement {
        val t = peek
        return when {
            isWord("explain") -> {
                p++
                val inner = statement()
                if (inner is Explain) fail("EXPLAIN cannot be nested", t)
                Explain(inner)
            }
            startsWith() -> {
                val with = with()
                when {
                    isWord("select") -> select(with)
                    isWord("insert") -> insert(with)
                    isWord("update") -> update(with)
                    isWord("delete") -> delete(with)
                    else -> fail("expected SELECT, INSERT, UPDATE or DELETE after WITH but found $peek")
                }
            }
            isWord("select") -> select()
            isWord("insert") -> insert()
            isWord("update") -> update()
            isWord("delete") -> delete()
            isWord("create") -> create()
            isWord("drop") -> drop()
            isWord("alter") -> alter()
            isWord("begin") -> {
                p++
                val mode = when {
                    accept("deferred") -> BeginMode.DEFERRED
                    accept("immediate") -> BeginMode.IMMEDIATE
                    isWord("exclusive") -> fail("BEGIN EXCLUSIVE is not supported")
                    else -> BeginMode.DEFERRED
                }
                accept("transaction")
                Begin(mode)
            }
            isWord("commit") || isWord("end") -> { p++; accept("transaction"); Commit }
            isWord("rollback") -> {
                p++
                accept("transaction")
                if (isWord("to")) fail("savepoints are not supported")
                Rollback
            }
            isWord("pragma") -> {
                p++
                val name = identifier("pragma name")
                val arg = if (accept("(")) identifier("pragma argument").also { expect(")") } else null
                Pragma(name.lowercase(), arg)
            }
            t.kind == TokenKind.EOF -> fail("empty statement")
            else -> fail("unknown statement starting with $t")
        }
    }

    private fun tableRef(): TableRef {
        val t = peek
        val name = identifier("table name")
        return TableRef(name, tableAlias(), t.pos)
    }

    private fun tableAlias(): String? = when {
        accept("as") -> identifier("alias")
        peek.kind == TokenKind.QUOTED || (peek.kind == TokenKind.WORD && peek.text.lowercase().let { it !in RESERVED && it !in JOIN_WORDS }) -> identifier("alias")
        else -> null
    }

    /** A table or a query in parentheses, for FROM and joins. */
    private fun fromItem(): FromItem {
        val t = peek
        if (!accept("(")) return tableRef()
        if (!startsQuery()) fail("only a query can be in parentheses in FROM")
        val query = subquery()
        val alias = tableAlias() ?: fail("a query in FROM needs a name: (SELECT …) AS name")
        if (isSymbol("(")) fail("column names after an alias are not supported; name the columns in the query")
        return DerivedTable(query, alias, t.pos)
    }

    /** WITH is not [RESERVED], for the same reason as [JOIN_WORDS]: it is a name unless another name follows. */
    private fun startsWith(): Boolean {
        if (!isWord("with")) return false
        val next = tokens[p + 1]
        return next.kind == TokenKind.QUOTED || (next.kind == TokenKind.WORD && next.text.lowercase() !in RESERVED)
    }

    private fun startsQuery() = isWord("select") || startsWith()

    /** The queries of a WITH clause; none if there is none. */
    private fun with(): List<Cte> {
        if (!startsWith()) return emptyList()
        p++
        val next = tokens[p + 1]
        // RECURSIVE is not reserved either: `WITH recursive AS (…)` defines a query of that name.
        val recursive = isWord("recursive") && (next.kind == TokenKind.QUOTED || (next.kind == TokenKind.WORD && next.text.lowercase() !in RESERVED))
        if (recursive) p++
        return commaList {
            val t = peek
            val name = identifier("name of a query")
            val columns = if (accept("(")) commaList { identifier("column name") }.also { expect(")") } else null
            expect("as")
            if (isWord("materialized") || isWord("not")) fail("[NOT] MATERIALIZED is not supported")
            expect("(")
            if (!startsQuery()) fail("only a SELECT can be in WITH")
            Cte(name, columns, subquery(), t.pos, recursive)
        }
    }

    /** The next join of a FROM clause, or null at its end. */
    private fun join(): Join? {
        val kind = when {
            accept(",") -> return Join(JoinKind.CROSS, fromItem(), noCondition())
            accept("cross") -> JoinKind.CROSS
            accept("inner") -> JoinKind.INNER
            accept("left") -> { accept("outer"); JoinKind.LEFT }
            isWord("right") || isWord("full") || isWord("natural") -> fail("${peek.text.uppercase()} JOIN is not supported")
            isWord("join") -> JoinKind.INNER
            else -> return null
        }
        expect("join")
        val table = fromItem()
        if (kind == JoinKind.CROSS) return Join(kind, table, noCondition())
        if (isWord("using")) fail("USING is not supported; use ON")
        if (!isWord("on")) fail("JOIN needs an ON condition; use CROSS JOIN for all combinations")
        p++
        return Join(kind, table, expr())
    }

    private fun noCondition(): Expr? = if (isWord("on") || isWord("using")) fail("a cross join takes no condition; use JOIN") else null

    /** A SELECT without what is about a whole query: WITH, ORDER BY and LIMIT. */
    private fun core(): Select {
        expect("select")
        val distinct = accept("distinct")
        if (!distinct) accept("all")
        val items = commaList { selectItem() }
        val from = if (accept("from")) fromItem() else null
        val joins = if (from == null) emptyList() else generateSequence { join() }.toList()
        val where = if (accept("where")) expr() else null
        val groupBy = if (accept("group")) { expect("by"); commaList { expr() } } else emptyList()
        val having = if (accept("having")) expr() else null
        return Select(items, from, where, distinct = distinct, groupBy = groupBy, having = having, joins = joins)
    }

    private fun setOp(): SetOp? = when {
        accept("union") -> if (accept("all")) SetOp.UNION_ALL else SetOp.UNION
        accept("intersect") -> SetOp.INTERSECT
        accept("except") -> SetOp.EXCEPT
        else -> null
    }

    private fun orderBy(): List<OrderItem> {
        if (!accept("order")) return emptyList()
        expect("by")
        return commaList {
            val e = expr()
            val desc = when {
                accept("desc") -> true
                accept("asc") -> false
                else -> false
            }
            if (isWord("nulls")) fail("NULLS FIRST/LAST is not supported")
            OrderItem(e, desc)
        }
    }

    private fun select(with: List<Cte> = with()): Select {
        val first = core()
        val terms = generateSequence {
            setOp()?.let { op ->
                if (op != SetOp.UNION_ALL && isWord("all")) fail("${op.sql} ALL is not supported")
                if (!isWord("select")) fail("expected SELECT after ${op.sql} but found $peek")
                SetTerm(op, core())
            }
        }.toList()
        val order = orderBy()
        var limit: Expr? = null
        var offset: Expr? = null
        if (accept("limit")) {
            limit = expr()
            if (isSymbol(",")) fail("use LIMIT n OFFSET m")
            if (accept("offset")) offset = expr()
        }
        if (order.isNotEmpty() || limit != null) {
            val at = peek
            setOp()?.let { fail("ORDER BY and LIMIT are about the whole query: they go after the last SELECT, not before ${it.sql}", at) }
        }
        return first.copy(orderBy = order, limit = limit, offset = offset, with = with, terms = terms)
    }

    private var nesting = 0

    /** A query and its closing parenthesis. */
    private fun subquery(): Select {
        if (++nesting > MAX_NESTING) fail("subqueries are nested too deeply")
        val s = select()
        expect(")")
        nesting--
        return s
    }

    private fun selectItem(): SelectItem {
        if (accept("*")) return SelectItem.Star
        if ((peek.kind == TokenKind.WORD || peek.kind == TokenKind.QUOTED) && isSymbol(".", tokens[p + 1]) && isSymbol("*", tokens[p + 2])) {
            val table = identifier("table name")
            p += 2
            return SelectItem.TableStar(table)
        }
        val e = expr()
        val alias = when {
            accept("as") -> identifier("alias")
            peek.kind == TokenKind.QUOTED || (peek.kind == TokenKind.WORD && peek.text.lowercase().let { it !in RESERVED && it !in SET_WORDS }) -> identifier("alias")
            else -> null
        }
        return SelectItem.Expression(e, alias)
    }

    private fun returning(): List<SelectItem>? = if (accept("returning")) commaList { selectItem() } else null

    private fun insert(with: List<Cte> = emptyList()): Insert {
        expect("insert")
        if (accept("or")) fail("INSERT OR … is not supported")
        expect("into")
        val at = peek
        val name = identifier("table name")
        val table = TableRef(name, if (startsWith()) null else tableAlias(), at.pos)
        val columns = if (accept("(")) commaList { identifier("column name") }.also { expect(")") } else null
        val query = if (startsQuery()) select() else null
        val rows: List<List<Expr>> = when {
            query != null -> emptyList()
            accept("default") -> { expect("values"); emptyList() }
            accept("values") -> commaList {
                expect("(")
                val values = commaList { expr() }
                expect(")")
                values
            }
            else -> fail("expected VALUES or SELECT but found $peek")
        }
        if (isWord("on")) fail("UPSERT is not supported")
        return Insert(table, columns, rows, returning(), query, with)
    }

    private fun update(with: List<Cte> = emptyList()): Update {
        expect("update")
        if (accept("or")) fail("UPDATE OR … is not supported")
        val table = tableRef()
        expect("set")
        val assignments = commaList {
            val t = peek
            val col = identifier("column name")
            expect("=")
            Assignment(col, expr(), t.pos)
        }
        if (isWord("from")) fail("UPDATE … FROM is not supported")
        val where = if (accept("where")) expr() else null
        return Update(table, assignments, where, returning(), with)
    }

    private fun delete(with: List<Cte> = emptyList()): Delete {
        expect("delete")
        expect("from")
        val table = tableRef()
        val where = if (accept("where")) expr() else null
        return Delete(table, where, returning(), with)
    }

    private fun ifNotExists(): Boolean {
        if (!accept("if")) return false
        expect("not"); expect("exists")
        return true
    }

    private fun ifExists(): Boolean {
        if (!accept("if")) return false
        expect("exists")
        return true
    }

    private fun create(): Statement {
        expect("create")
        if (isWord("temp") || isWord("temporary")) fail("temporary tables are not supported")
        if (isWord("view") || isWord("trigger") || isWord("virtual")) fail("${peek.text.uppercase()} is not supported")
        val unique = accept("unique")
        if (unique || isWord("index")) {
            expect("index")
            val ine = ifNotExists()
            val name = identifier("index name")
            expect("on")
            val table = identifier("table name")
            expect("(")
            val cols = commaList {
                val c = identifier("column name")
                val desc = when {
                    accept("desc") -> true
                    accept("asc") -> false
                    else -> false
                }
                IndexedColumn(c, desc)
            }
            expect(")")
            if (isWord("where")) fail("partial indexes are not supported")
            return CreateIndex(name, table, cols, unique, ine)
        }
        expect("table")
        val ine = ifNotExists()
        val name = identifier("table name")
        if (isWord("as")) fail("CREATE TABLE … AS is not supported")
        expect("(")
        val columns = ArrayList<ColumnDef>()
        val constraints = ArrayList<TableConstraint>()
        do {
            if (isWord("constraint") || isWord("primary") || isWord("unique") || isWord("check") || isWord("foreign")) {
                constraints += tableConstraint()
            } else {
                if (constraints.isNotEmpty()) fail("column definitions must come before table constraints")
                columns += columnDef()
            }
        } while (accept(","))
        expect(")")
        if (isWord("without") || isWord("strict")) fail("table options are not supported")
        return CreateTable(name, ine, columns, constraints)
    }

    private fun columnDef(): ColumnDef {
        val t = peek
        val name = identifier("column name")
        val typeTok = peek
        if (typeTok.kind != TokenKind.WORD) fail("expected a type (INTEGER, TEXT, BLOB or BOOLEAN) for column '$name'")
        val type = SqlType.parse(typeTok.text)
            ?: fail("unknown type '${typeTok.text}' (expected INTEGER, TEXT, BLOB or BOOLEAN)", typeTok)
        p++
        if (isSymbol("(")) fail("type parameters are not supported", peek)
        var c = ColumnConstraints()
        while (true) {
            if (accept("constraint")) identifier("constraint name")
            c = when {
                accept("primary") -> {
                    expect("key")
                    if (c.primaryKey) fail("duplicate PRIMARY KEY")
                    val desc = accept("desc").also { if (!it) accept("asc") }
                    val auto = accept("autoincrement")
                    c.copy(primaryKey = true, primaryKeyDescending = desc, autoincrement = auto)
                }
                accept("not") -> { expect("null"); c.copy(notNull = true) }
                isWord("null") -> { p++; c }
                accept("unique") -> c.copy(unique = true)
                accept("check") -> {
                    expect("(")
                    val e = expr()
                    expect(")")
                    c.copy(checks = c.checks + e)
                }
                accept("default") -> {
                    if (c.default != null) fail("duplicate DEFAULT")
                    c.copy(default = defaultValue())
                }
                accept("references") -> c.copy(references = foreignKeyClause())
                isWord("collate") || isWord("generated") || isWord("as") -> fail("${peek.text.uppercase()} is not supported")
                else -> break
            }
        }
        return ColumnDef(name, type, c, t.pos)
    }

    /** DEFAULT takes a literal, a signed integer, or a parenthesised expression (checked to be constant later). */
    private fun defaultValue(): Expr {
        if (accept("(")) {
            val e = expr()
            expect(")")
            return e
        }
        val t = peek
        if (isSymbol("-") || isSymbol("+")) return unary()
        return when (t.kind) {
            TokenKind.STRING, TokenKind.INTEGER, TokenKind.BLOB -> primary()
            TokenKind.WORD -> if (isWord("null") || isWord("true") || isWord("false")) primary() else fail("DEFAULT must be a literal or a parenthesised expression")
            else -> fail("DEFAULT must be a literal or a parenthesised expression")
        }
    }

    private fun foreignKeyClause(): ForeignKeyClause {
        val table = identifier("table name")
        val cols = if (accept("(")) commaList { identifier("column name") }.also { expect(")") } else null
        var onDelete = OnDelete.NO_ACTION
        while (isWord("on")) {
            p++
            if (accept("update")) fail("ON UPDATE actions are not supported")
            expect("delete")
            onDelete = when {
                accept("cascade") -> OnDelete.CASCADE
                accept("restrict") -> OnDelete.RESTRICT
                accept("no") -> { expect("action"); OnDelete.NO_ACTION }
                isWord("set") -> fail("ON DELETE SET NULL/DEFAULT is not supported")
                else -> fail("expected CASCADE, RESTRICT or NO ACTION")
            }
        }
        if (isWord("deferrable") || isWord("match")) fail("${peek.text.uppercase()} is not supported")
        return ForeignKeyClause(table, cols, onDelete)
    }

    private fun tableConstraint(): TableConstraint {
        if (accept("constraint")) identifier("constraint name")
        fun columns(): List<String> {
            expect("(")
            val cols = commaList {
                val c = identifier("column name")
                if (accept("desc")) fail("DESC is not supported in table constraints")
                accept("asc")
                c
            }
            expect(")")
            return cols
        }
        return when {
            accept("primary") -> {
                expect("key")
                val cols = columns()
                if (isWord("autoincrement")) fail("AUTOINCREMENT is only allowed on an INTEGER PRIMARY KEY column")
                TableConstraint.PrimaryKey(cols)
            }
            accept("unique") -> TableConstraint.Unique(columns())
            accept("check") -> {
                expect("(")
                val e = expr()
                expect(")")
                TableConstraint.Check(e)
            }
            accept("foreign") -> {
                expect("key")
                val cols = columns()
                expect("references")
                TableConstraint.ForeignKey(cols, foreignKeyClause())
            }
            else -> fail("expected a table constraint")
        }
    }

    private fun drop(): Statement {
        expect("drop")
        return when {
            accept("table") -> { val ie = ifExists(); DropTable(identifier("table name"), ie) }
            accept("index") -> { val ie = ifExists(); DropIndex(identifier("index name"), ie) }
            else -> fail("expected TABLE or INDEX")
        }
    }

    private fun alter(): Statement {
        expect("alter")
        expect("table")
        val table = identifier("table name")
        if (isWord("rename") || isWord("drop")) fail("ALTER TABLE ${peek.text.uppercase()} is not supported")
        expect("add")
        accept("column")
        return AddColumn(table, columnDef())
    }

    // --- expressions ---

    fun expr(): Expr = or()

    private fun or(): Expr {
        var l = and()
        while (isWord("or")) {
            val t = peek; p++
            l = Binary(BinaryOp.OR, l, and(), t.pos)
        }
        return l
    }

    private fun and(): Expr {
        var l = not()
        while (isWord("and")) {
            val t = peek; p++
            l = Binary(BinaryOp.AND, l, not(), t.pos)
        }
        return l
    }

    private fun not(): Expr {
        if (isWord("not")) {
            val t = peek; p++
            return Unary(UnaryOp.NOT, not(), t.pos)
        }
        return equality()
    }

    private fun equality(): Expr {
        var l = comparison()
        while (true) {
            val t = peek
            l = when {
                isSymbol("=") || isSymbol("==") -> { p++; Binary(BinaryOp.EQ, l, comparison(), t.pos) }
                isSymbol("<>") || isSymbol("!=") -> { p++; Binary(BinaryOp.NE, l, comparison(), t.pos) }
                isWord("is") -> {
                    p++
                    val neg = accept("not")
                    if (accept("null")) IsNull(l, neg, t.pos)
                    else {
                        if (isWord("distinct")) fail("IS [NOT] DISTINCT FROM is not supported; use IS / IS NOT")
                        Binary(if (neg) BinaryOp.IS_NOT else BinaryOp.IS, l, comparison(), t.pos)
                    }
                }
                isWord("notnull") -> { p++; IsNull(l, true, t.pos) }
                isWord("isnull") -> { p++; IsNull(l, false, t.pos) }
                isWord("like") -> { p++; like(l, false, t) }
                isWord("between") -> { p++; between(l, false, t) }
                isWord("in") -> { p++; inList(l, false, t) }
                isWord("glob") || isWord("regexp") || isWord("match") -> fail("${t.text.uppercase()} is not supported")
                isWord("not") -> {
                    val next = tokens[p + 1]
                    when {
                        isWord("like", next) -> { p += 2; like(l, true, t) }
                        isWord("between", next) -> { p += 2; between(l, true, t) }
                        isWord("null", next) -> { p += 2; IsNull(l, true, t.pos) }
                        isWord("in", next) -> { p += 2; inList(l, true, t) }
                        else -> return l
                    }
                }
                else -> return l
            }
        }
    }

    private fun like(l: Expr, negated: Boolean, t: Token): Expr {
        val pattern = comparison()
        val escape = if (accept("escape")) comparison() else null
        return Like(l, pattern, escape, negated, t.pos)
    }

    private fun between(l: Expr, negated: Boolean, t: Token): Expr {
        val lo = comparison()
        expect("and")
        val hi = comparison()
        return Between(l, lo, hi, negated, t.pos)
    }

    private fun inList(l: Expr, negated: Boolean, t: Token): Expr {
        expect("(")
        if (startsQuery()) return InSelect(l, subquery(), negated, t.pos)
        val items = if (isSymbol(")")) emptyList() else commaList { expr() }
        expect(")")
        return InList(l, items, negated, t.pos)
    }

    private fun comparison(): Expr {
        var l = additive()
        while (true) {
            val t = peek
            val op = when {
                isSymbol("<") -> BinaryOp.LT
                isSymbol("<=") -> BinaryOp.LE
                isSymbol(">") -> BinaryOp.GT
                isSymbol(">=") -> BinaryOp.GE
                else -> return l
            }
            p++
            l = Binary(op, l, additive(), t.pos)
        }
    }

    private fun additive(): Expr {
        var l = multiplicative()
        while (true) {
            val t = peek
            val op = when {
                isSymbol("+") -> BinaryOp.ADD
                isSymbol("-") -> BinaryOp.SUB
                else -> return l
            }
            p++
            l = Binary(op, l, multiplicative(), t.pos)
        }
    }

    private fun multiplicative(): Expr {
        var l = concat()
        while (true) {
            val t = peek
            val op = when {
                isSymbol("*") -> BinaryOp.MUL
                isSymbol("/") -> BinaryOp.DIV
                isSymbol("%") -> BinaryOp.MOD
                else -> return l
            }
            p++
            l = Binary(op, l, concat(), t.pos)
        }
    }

    private fun concat(): Expr {
        var l = unary()
        while (isSymbol("||")) {
            val t = peek; p++
            l = Binary(BinaryOp.CONCAT, l, unary(), t.pos)
        }
        return l
    }

    private fun unary(): Expr {
        val t = peek
        if (isSymbol("-")) {
            p++
            // Fold "-literal" so that -9223372036854775808 (Long.MIN_VALUE) can be written.
            val n = peek
            if (n.kind == TokenKind.INTEGER) {
                p++
                val v = ("-" + n.text).toLongOrNull() ?: fail("integer literal out of range", n)
                return Literal(SqlValue.Int(v), t.pos)
            }
            return Unary(UnaryOp.NEG, unary(), t.pos)
        }
        if (isSymbol("+")) {
            p++
            return Unary(UnaryOp.PLUS, unary(), t.pos)
        }
        if (isSymbol("~")) fail("bitwise operators are not supported")
        return primary()
    }

    private fun primary(): Expr {
        val t = peek
        when (t.kind) {
            TokenKind.INTEGER -> {
                p++
                val v = t.text.toLongOrNull() ?: fail("integer literal out of range", t)
                return Literal(SqlValue.Int(v), t.pos)
            }
            TokenKind.STRING -> { p++; return Literal(SqlValue.Text(t.text), t.pos) }
            TokenKind.BLOB -> {
                p++
                val bytes = ByteArray(t.text.length / 2) { i ->
                    (Lexer.hexValue(t.text[2 * i]) * 16 + Lexer.hexValue(t.text[2 * i + 1])).toByte()
                }
                return Literal(SqlValue.Blob(bytes), t.pos)
            }
            TokenKind.PARAM -> {
                p++
                if (named.isNotEmpty()) fail("cannot mix ? and :name parameters", t)
                usedPositional = true
                positional++
                return Param(positional, null, t.pos)
            }
            TokenKind.NAMED_PARAM -> {
                p++
                if (usedPositional) fail("cannot mix ? and :name parameters", t)
                val index = named.getOrPut(t.text) { named.size + 1 }
                return Param(index, t.text, t.pos)
            }
            TokenKind.SYMBOL -> {
                if (isSymbol("(")) {
                    p++
                    if (startsQuery()) return Subquery(subquery(), t.pos)
                    val e = expr()
                    if (isSymbol(",")) fail("row values are not supported")
                    expect(")")
                    return e
                }
                fail("unexpected $t")
            }
            TokenKind.WORD -> {
                when {
                    isWord("null") -> { p++; return Literal(SqlValue.Null, t.pos) }
                    isWord("true") -> { p++; return Literal(SqlValue.TRUE, t.pos) }
                    isWord("false") -> { p++; return Literal(SqlValue.FALSE, t.pos) }
                    isWord("exists") -> { p++; expect("("); return Exists(subquery(), t.pos) }
                    isWord("case") || isWord("cast") -> fail("${t.text.uppercase()} is not supported yet")
                }
                if (isSymbol("(", tokens[p + 1])) return functionCall()
                return columnRef()
            }
            TokenKind.QUOTED -> return columnRef()
            TokenKind.EOF -> fail("unexpected end of input")
        }
    }

    private fun columnRef(): Expr {
        val t = peek
        val first = identifier("column name")
        if (accept(".")) {
            val col = identifier("column name")
            return ColumnRef(first, col, t.pos)
        }
        return ColumnRef(null, first, t.pos)
    }

    private fun functionCall(): Expr {
        val t = peek
        val name = t.text
        p += 2 // name and "("
        val distinct = accept("distinct")
        if (distinct && isSymbol("*")) fail("DISTINCT needs an expression, not *")
        if (accept("*")) {
            expect(")")
            return FunctionCall(name, emptyList(), star = true, pos = t.pos, over = over())
        }
        val args = if (isSymbol(")")) emptyList() else commaList { expr() }
        expect(")")
        return FunctionCall(name, args, pos = t.pos, distinct = distinct, over = over())
    }

    /** What makes the call before it a window function, if it is there. OVER is not [RESERVED]: without a window it is an alias. */
    private fun over(): Window? {
        val next = tokens.getOrNull(p + 1) ?: return null
        if (isWord("filter") && isSymbol("(", next)) fail("FILTER is not supported")
        if (!isWord("over")) return null
        if (!isSymbol("(", next)) {
            val goesOn = next.kind == TokenKind.WORD && next.text.lowercase().let { it in RESERVED || it in SET_WORDS }
            if (!goesOn && (next.kind == TokenKind.WORD || next.kind == TokenKind.QUOTED)) fail("OVER needs a window in parentheses; WINDOW with a name is not supported", next)
            return null
        }
        p += 2
        val partition = if (accept("partition")) { expect("by"); commaList { expr() } } else emptyList()
        val order = orderBy()
        if (isWord("rows") || isWord("range") || isWord("groups")) fail("${peek.text.uppercase()} in OVER is not supported")
        expect(")")
        return Window(partition, order)
    }
}
