package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.BinaryOp
import nv.compiler.parser.CallArg

/**
 * The members of the built-in types: strings, arrays, maps, numbers, chars, results, sequences,
 * channels, tasks and buffers. Each is a row: the names it answers to and how a call of it is built.
 *
 * The rows are the one statement of what exists. What a misspelt member is compared with
 * ([names]), and the name another reader of the program knows a member by whatever the program
 * called it ([canonical], which `nv prove` uses), are read from them and cannot fall behind.
 */
internal class Member(val names: List<String>, val build: On.() -> X?)

/** A call of a member, as its row sees it: the receiver, the name as written, and the arguments, elaborated as they are asked for. */
internal class On(private val elab: Elaborator, val recv: X, val name: String, val args: List<CallArg>, val span: SourceSpan?, private val taken: IntArray) {
    val t: Ty = recv.ty.head()
    /** The element type of an array, sequence, channel, task or buffer. */
    val el: Ty get() = when (t) {
        is TArray -> t.elem; is TSeq -> t.elem; is TChan -> t.elem; is TTask -> t.elem; is TBuffer -> t.elem
        else -> error("${t.show()} has no element type")
    }

    fun arg(i: Int, ty: Ty? = null): X {
        val a = args.getOrNull(i) ?: elab.err("'$name' needs ${i + 1} argument(s)", span)
        taken[0] = maxOf(taken[0], i + 1)
        val x = elab.expr(a.expr, ty)
        return if (ty != null) elab.coerce(x, ty, a.expr.span) else x
    }
    fun none() = args.isEmpty()
    /** Argument [i] when it is a lambda that can be built in place of a call ([Elaborator.inPlace]), of [takes] parameters. */
    fun body(i: Int, takes: Int = 1): ((List<X>, Ty?) -> X)? = elab.inPlace(args.getOrNull(i)?.expr, takes)?.also { taken[0] = maxOf(taken[0], i + 1) }
    /**
     * The receiver, an array, walked in place: [each] gives the statements for an element, [result]
     * is what the call is worth, a local that [first] set up. [stop] is the name to `break` to.
     */
    fun loop(result: Var, first: X, stop: String? = null, each: (X) -> List<S>): X {
        val (letA, a) = elab.temp(recv, "arr")
        val walk = elab.eachOf(a, el, stop, each)
        return XBlock(listOf(letA, SLet(result, first)) + walk, XLocal(result))
    }
    fun fn(i: Int, ps: List<Ty>, ret: Ty) = arg(i, TFn(ps, ret))
}

internal class Members(fill: Members.() -> Unit) {
    private val rows = HashMap<String, Member>()
    /** Every name a member of the type answers to. */
    val names: Set<String> get() = rows.keys

    init { fill() }

    /** A member and the other names it is known by; the first is its own. */
    fun m(vararg names: String, build: On.() -> X?) {
        val row = Member(names.toList(), build)
        for (n in names) check(rows.put(n, row) == null) { "two built-in members named '$n'" }
    }
    /** Members that are built alike and are not one another: each name is a row of its own. */
    fun each(vararg names: String, build: On.() -> X?) { for (n in names) m(n, build = build) }

    operator fun get(name: String): Member? = rows[name]
}

internal class Builtins(private val e: Elaborator) {
    /** The members of [t], or null for a type that has none of its own. */
    fun of(t: Ty): Members? = when (t.head()) {
        TStr -> str
        is TArray -> array
        is TMap -> map
        TInt -> int
        TFloat -> float
        TChar -> char
        TBool -> bool
        TAny -> any
        is TResult -> result
        is TSeq -> seq
        is TChan -> chan
        is TBuffer -> buffer
        is TTask -> task
        is TFn -> function
        else -> null
    }

    /** Every name a member of [t] answers to, for "did you mean". */
    fun names(t: Ty): Collection<String> = of(t)?.names ?: emptyList()

    /** The name a member of [t] is known by, whichever of its names was written; [name] itself if the type has no such member. */
    fun canonical(t: Ty, name: String): String = of(t)?.get(name)?.names?.first() ?: name

    /** Every name that the members of an array or a map called [known] answer to. */
    fun spellings(known: Collection<String>): Set<String> =
        listOf(array, map).flatMap { t -> known.flatMap { t[it]?.names ?: emptyList() } }.toSet()

    fun call(recv: X, name: String, args: List<CallArg>, span: SourceSpan?, taken: IntArray): X? {
        val row = of(recv.ty)?.get(name) ?: return null
        return row.build(On(e, recv, name, args, span, taken))
    }

    private val str: Members = with(e) { Members {
        m("charAt") { if (args.size == 1) retype(rt("nv_str_char_at", TInt, recv, arg(0, TInt)), TChar) else null }
        m("join") { if (args.size == 1) rt("nv_array_join", TStr, arg(0), recv) else null }
        m("first") { if (none()) rt("nv_str_first", TNullable(TChar), recv) else null }
        m("last") { if (none()) rt("nv_str_last", TNullable(TChar), recv) else null }
        m("isNotEmpty") { if (none()) XNot(rt("nv_str_is_empty", TBool, recv)) else null }
        // `format` is a function of std.fmt; the name is here so that a misspelling finds it.
        m("format") { null }

        /** A method that is one runtime function of the string and what follows: each parameter is its type, and its value where it may be left out. */
        fun s(names: String, sym: String, ret: Ty, vararg ps: Pair<Ty, X?>) = m(*names.split(",").toTypedArray()) {
            val need = ps.count { it.second == null }
            if (args.size < need || args.size > ps.size) err("'$name' takes ${if (need == ps.size) "$need" else "$need to ${ps.size}"} argument(s)", span)
            XRt(sym, listOf(recv) + ps.mapIndexed { i, (ty, dflt) -> if (i < args.size) arg(i, ty) else dflt!! }, ret)
        }
        val text = TStr to null; val whole = TInt to null
        s("length,len,size", "nv_str_len", TInt)
        // `count()` is the length, as of an array; with a condition, the characters it holds for; with a text or a character, how often it stands there.
        m("count") {
            if (none()) return@m rt("nv_str_len", TInt, recv)
            if (args.size != 1) err("'count' takes a condition on a character, a text or a character, or nothing", span)
            if (args[0].expr is nv.compiler.parser.LambdaExpr) return@m rt("nv_array_count_where", TInt, rt("nv_str_chars", TArray(TChar), recv), fn(0, listOf(TChar), TBool))
            val x = arg(0)
            when (x.ty.head()) {
                TStr -> rt("nv_str_count", TInt, recv, x)
                TChar -> rt("nv_str_count", TInt, recv, rt("nv_char_to_str", TStr, x))
                is TFn -> rt("nv_array_count_where", TInt, rt("nv_str_chars", TArray(TChar), recv), coerce(x, TFn(listOf(TChar), TBool), span))
                else -> err("'count' takes a condition on a character (`c → c.isDigit()`), a text or a character, and this is ${x.ty.zonk().show()}", span)
            }
        }
        s("byteLength", "nv_str_byte_len", TInt)
        s("isEmpty", "nv_str_is_empty", TBool)
        s("upper,toUpper,toUpperCase,uppercase,uppercased", "nv_str_to_upper", TStr)
        s("lower,toLower,toLowerCase,lowercase,lowercased", "nv_str_to_lower", TStr)
        s("trim,strip", "nv_str_trim", TStr)
        s("trimStart,trimLeft", "nv_str_trim_start", TStr)
        s("trimEnd,trimRight", "nv_str_trim_end", TStr)
        s("contains,includes", "nv_str_contains", TBool, text)
        s("startsWith,hasPrefix", "nv_str_starts_with", TBool, text)
        s("endsWith,hasSuffix", "nv_str_ends_with", TBool, text)
        s("removePrefix,trimPrefix,stripPrefix,withoutPrefix,removeprefix", "nv_str_remove_prefix", TStr, text)
        s("removeSuffix,trimSuffix,stripSuffix,withoutSuffix,removesuffix", "nv_str_remove_suffix", TStr, text)
        s("indexOf", "nv_str_index_of", TInt, text)
        s("lastIndexOf", "nv_str_last_index_of", TInt, text)
        s("split", "nv_str_split", TArray(TStr), text)
        s("lines", "nv_str_lines", TArray(TStr))
        s("chars", "nv_str_chars", TArray(TChar))
        s("bytes", "nv_str_bytes", TArray(TInt))
        s("replace,replaceAll", "nv_str_replace", TStr, text, text)
        s("repeat", "nv_str_repeat", TStr, whole)
        s("reversed,reverse", "nv_str_reverse", TStr)
        s("slice,substring,substr", "nv_str_slice", TStr, whole, TInt to XInt(Long.MAX_VALUE))
        // `"ff".toInt(16)`: the digits of that radix, with or without the prefix that says it (`0x`, `0o`, `0b`).
        m("toInt", "parseInt") {
            if (none()) rt("nv_str_to_int", TNullable(TInt), recv)
            else if (args.size == 1) rt("nv_str_to_int_radix", TNullable(TInt), recv, arg(0, TInt))
            else err("'$name' takes 0 to 1 argument(s): the radix", span)
        }
        s("toFloat,parseFloat", "nv_str_to_float", TNullable(TFloat))
        s("padLeft,padStart", "nv_str_pad_left", TStr, whole, TStr to XStr(" "))
        s("padRight,padEnd", "nv_str_pad_right", TStr, whole, TStr to XStr(" "))
        s("capitalize,capitalized", "nv_str_capitalize", TStr)
        s("count_of,occurrences", "nv_str_count", TInt, text)
    } }

    private val array: Members = with(e) { Members {
        m("length", "len", "count", "size") {
            if (none()) rt("nv_array_len", TInt, recv)
            else if (name == "count") {
                val f = body(0) ?: return@m rt("nv_array_count_where", TInt, recv, fn(0, listOf(el), TBool))
                val n = Var(fresh("\$n"), TInt, true)
                loop(n, XInt(0)) { x -> listOf(SIf(f(listOf(x), TBool), listOf(SAssign(n, XBin(BinaryOp.PLUS, XLocal(n), XInt(1), TInt, null))), emptyList())) }
            } else null
        }
        m("isEmpty") { XBin(BinaryOp.EQ, rt("nv_array_len", TInt, recv), XInt(0), TBool, null) }
        m("isNotEmpty") { XBin(BinaryOp.NEQ, rt("nv_array_len", TInt, recv), XInt(0), TBool, null) }
        m("first") { if (none()) rt("nv_array_first", TNullable(el), recv) else rt("nv_array_find", TNullable(el), recv, fn(0, listOf(el), TBool)) }
        m("last") { rt("nv_array_last", TNullable(el), recv) }
        m("get") { rt("nv_array_at", TNullable(el), recv, arg(0, TInt)) }
        m("push", "append", "add") { rt("nv_array_push", TUnit, recv, word(copyIfStruct(arg(0, el)))) }
        m("pop", "removeLast") { unword(rt("nv_array_pop", TWord, recv), el) }
        m("popLast") { rt("nv_array_pop_last", TNullable(el), recv) }
        m("insert") { rt("nv_array_insert", TUnit, recv, arg(0, TInt), word(arg(1, el))) }
        m("removeAt") { unword(rt("nv_array_remove_at", TWord, recv, arg(0, TInt)), el) }
        m("remove") { rt("nv_array_remove", TBool, recv, word(arg(0, el))) }
        m("clear") { rt("nv_array_clear", TUnit, recv) }
        m("set") { rt("nv_array_set", TUnit, recv, arg(0, TInt), word(arg(1, el))) }
        m("contains", "includes") { rt("nv_array_contains", TBool, recv, word(arg(0, el))) }
        m("indexOf") { rt("nv_array_index_of", TInt, recv, word(arg(0, el))) }
        m("map") {
            val u = meta()
            val f = body(0) ?: return@m rt("nv_array_map", TArray(u), recv, fn(0, listOf(el), u), descOf(u))
            // The result has the length the array had on entry, and each element is stored at its
            // place: a counted loop over two arrays, which is emitted without bounds checks when
            // the body calls nothing. (A body that shortens the array it maps panics on the read.)
            val (letA, a) = temp(recv, "arr")
            val (letN, n) = temp(rt("nv_array_len", TInt, a), "n")
            val out = Var(fresh("\$out"), TArray(u), false)
            val i = Var(fresh("\$i"), TInt, true)
            val v = f(listOf(unword(rt("nv_array_get", TWord, a, XLocal(i)), el)), null)
            // A body that gives nothing makes an array of nothings, as the closure did.
            val put = if (v.ty.head() == TUnit) { unify(u, TUnit); listOf(SExpr(v)) }
                else { unify(u, v.ty); listOf(SExpr(rt("nv_array_set", TUnit, XLocal(out), XLocal(i), word(v)))) }
            val walk = SWhile(XBin(BinaryOp.LT, XLocal(i), n, TBool, null), put, null, listOf(SAssign(i, XBin(BinaryOp.PLUS, XLocal(i), XInt(1), TInt, null))))
            XBlock(listOf(letA, letN, SLet(out, rt("nv_array_sized", TArray(u), n, descOf(u))), SLet(i, XInt(0)), walk), XLocal(out))
        }
        m("flatMap") { val u = meta(); val f = fn(0, listOf(el), TArray(u)); rt("nv_array_flat_map", TArray(u), recv, f, descOf(u)) }
        m("filter", "where") {
            val f = body(0) ?: return@m rt("nv_array_filter", recv.ty, recv, fn(0, listOf(el), TBool))
            val out = Var(fresh("\$out"), recv.ty, false)
            loop(out, rt("nv_array_new", recv.ty, XInt(0), descOf(el))) { x ->
                val (letX, v) = temp(x, "x")
                listOf(letX, SIf(f(listOf(v), TBool), listOf(SExpr(rt("nv_array_push", TUnit, XLocal(out), word(v)))), emptyList()))
            }
        }
        m("forEach", "each") {
            val f = body(0) ?: return@m rt("nv_array_each", TUnit, recv, fn(0, listOf(el), TUnit))
            val (letA, a) = temp(recv, "arr")
            XBlock(listOf(letA) + eachOf(a, el) { x -> listOf(SExpr(f(listOf(x), TUnit))) }, XUnit)
        }
        m("reduce", "fold") {
            val init = arg(0)
            val acc: Ty = if (init.ty.head() == TInt && el.head() == TFloat) TFloat else init.ty
            val f = body(1, 2) ?: return@m unword(rt("nv_array_reduce", TWord, recv, word(coerce(init, acc, span)), fn(1, listOf(acc, el), acc)), acc)
            val sum = Var(fresh("\$acc"), acc, true)
            loop(sum, coerce(init, acc, span)) { x -> listOf(SAssign(sum, f(listOf(XLocal(sum), x), acc))) }
        }
        /** `any` and `all`: the answer is [found] as soon as the condition is that for an element. */
        fun On.search(found: Boolean, sym: String): X {
            val f = body(0) ?: return rt(sym, TBool, recv, fn(0, listOf(el), TBool))
            val hit = Var(fresh("\$hit"), TBool, true)
            val stop = fresh("search")
            return loop(hit, XBool(!found), stop) { x ->
                val c = f(listOf(x), TBool)
                listOf(SIf(if (found) c else XNot(c), listOf(SAssign(hit, XBool(found)), SBreak(stop)), emptyList()))
            }
        }
        m("any") { if (none()) rt("nv_array_any_true", TBool, recv) else search(true, "nv_array_any") }
        m("all") { if (none()) rt("nv_array_all_true", TBool, recv) else search(false, "nv_array_all") }
        m("find") { rt("nv_array_find", TNullable(el), recv, fn(0, listOf(el), TBool)) }
        m("findIndex", "indexWhere") { rt("nv_array_find_index", TInt, recv, fn(0, listOf(el), TBool)) }
        m("sum") { unword(rt("nv_array_sum", TWord, recv), el) }
        m("product") { unword(rt("nv_array_product", TWord, recv), el) }
        m("min") { unword(rt("nv_array_min", TWord, recv), el) }
        m("max") { unword(rt("nv_array_max", TWord, recv), el) }
        m("average", "mean") { rt("nv_array_mean", TFloat, recv) }
        // `sorted` gives a new array and `sort` orders this one; with a comparison both give a new array.
        each("sorted", "sort") {
            if (none()) (if (name == "sort") rt("nv_array_sort_in_place", TUnit, recv) else rt("nv_array_sorted", recv.ty, recv))
            else rt("nv_array_sorted_with", recv.ty, recv, fn(0, listOf(el, el), TBool))
        }
        m("sortedBy", "sortBy") { val k = meta(); val f = fn(0, listOf(el), k); rt("nv_array_sorted_by", recv.ty, recv, f, descOf(k)) }
        m("reversed", "reverse") { rt("nv_array_reversed", recv.ty, recv) }
        m("join") { rt("nv_array_join", TStr, recv, if (none()) XStr("") else arg(0, TStr)) }
        m("slice") { rt("nv_array_slice", recv.ty, recv, arg(0, TInt), if (args.size > 1) arg(1, TInt) else XInt(Long.MAX_VALUE)) }
        m("take") { rt("nv_array_slice", recv.ty, recv, XInt(0), arg(0, TInt)) }
        m("drop", "skip") { rt("nv_array_slice", recv.ty, recv, arg(0, TInt), XInt(Long.MAX_VALUE)) }
        m("copy", "clone", "toArray") { rt("nv_array_copy", recv.ty, recv) }
        m("concat") { rt("nv_array_concat", recv.ty, recv, arg(0, recv.ty)) }
        m("distinct", "unique") { rt("nv_array_distinct", recv.ty, recv) }
        m("zip") {
            val other = arg(0); val oe = (other.ty.head() as? TArray)?.elem ?: err("zip needs an array", span)
            rt("nv_array_zip", TArray(TTuple(listOf(el, oe))), recv, other)
        }
        m("enumerate", "enumerated", "indexed") { rt("nv_array_enumerate", TArray(TTuple(listOf(TInt, el))), recv) }
        m("lazy", "asSequence", "stream") { rt("nv_gen_from_array", TSeq(el), recv) }
        m("pushAll", "addAll", "appendAll", "extend") { rt("nv_array_push_all", TUnit, recv, arg(0, recv.ty)) }
        m("chunked", "chunks") { rt("nv_array_chunked", TArray(recv.ty), recv, arg(0, TInt)) }
        m("groupBy") { val k = meta(); val f = fn(0, listOf(el), k); rt("nv_array_group_by", TMap(k, recv.ty), recv, f, descOf(k), descOf(recv.ty)) }
        each("minBy", "maxBy") { val k = meta(); val f = fn(0, listOf(el), k); rt("nv_array_extreme_by", TNullable(el), recv, f, descOf(k), XInt(if (name == "minBy") -1 else 1)) }
    } }

    private val map: Members = with(e) { Members {
        fun On.k() = (t as TMap).key
        fun On.v() = (t as TMap).value
        m("length", "len", "count", "size") { rt("nv_map_len", TInt, recv) }
        m("isEmpty") { XBin(BinaryOp.EQ, rt("nv_map_len", TInt, recv), XInt(0), TBool, null) }
        m("keys") { rt("nv_map_keys", TArray(k()), recv) }
        m("values") { rt("nv_map_values", TArray(v()), recv) }
        m("entries", "items") { rt("nv_map_entries", TArray(TTuple(listOf(k(), v()), listOf("key", "value"))), recv) }
        m("contains", "containsKey", "has", "hasKey") { rt("nv_map_has", TBool, recv, word(arg(0, k()))) }
        m("get") {
            if (args.size == 2) unword(rt("nv_map_get_or", TWord, recv, word(arg(0, k())), word(arg(1, v()))), v())
            else rt("nv_map_lookup", TNullable(v()), recv, word(arg(0, k())))
        }
        m("getOrDefault", "getOr") { unword(rt("nv_map_get_or", TWord, recv, word(arg(0, k())), word(arg(1, v()))), v()) }
        m("set", "put", "insert") { rt("nv_map_set", TUnit, recv, word(arg(0, k())), word(copyIfStruct(arg(1, v())))) }
        m("remove", "delete") { rt("nv_map_remove", TBool, recv, word(arg(0, k()))) }
        m("forEach", "each") { rt("nv_map_each", TUnit, recv, arg(0, TFn(listOf(k(), v()), TUnit))) }
        m("setAll", "putAll", "addAll", "merge", "update") { rt("nv_map_set_all", TUnit, recv, arg(0, recv.ty)) }
        m("copy", "clone") { rt("nv_map_copy", recv.ty, recv, descOf(k()), descOf(v())) }
        m("mapValues") { val u = meta(); val f = arg(0, TFn(listOf(v()), u)); rt("nv_map_map_values", TMap(k(), u), recv, f, descOf(k()), descOf(u)) }
    } }

    private val int: Members = with(e) { Members {
        m("toFloat") { XConv(Conv.INT_TO_FLOAT, recv, TFloat) }
        m("toInt") { recv }
        m("toChar") { retype(recv, TChar) }
        m("abs") { val (l, a) = temp(recv, "a"); XBlock(listOf(l), XIf(XBin(BinaryOp.LT, a, XInt(0), TBool, null), XNeg(a), a, TInt)) }
        m("pow") { XBin(BinaryOp.POWER, recv, arg(0, TInt), TInt, span) }
        m("isEven") { XBin(BinaryOp.EQ, XBin(BinaryOp.BIT_AND, recv, XInt(1), TInt, null), XInt(0), TBool, null) }
        m("isOdd") { XBin(BinaryOp.NEQ, XBin(BinaryOp.BIT_AND, recv, XInt(1), TInt, null), XInt(0), TBool, null) }
        // One processor instruction each, where the processor has it.
        m("countOnes", "popCount") { XPrim("int.ctpop", listOf(recv), TInt) }
        m("leadingZeros") { XPrim("int.ctlz", listOf(recv), TInt) }
        m("trailingZeros") { XPrim("int.cttz", listOf(recv), TInt) }
        m("byteSwap") { XPrim("int.bswap", listOf(recv), TInt) }
        m("mulHigh") { XPrim("int.mulhigh", listOf(recv, arg(0, TInt)), TInt) }
        // Arithmetic that says what it does at the edge of `int`, whatever the build: `wrapping…`
        // keeps the low 64 bits, `checked…` gives nil when the result does not fit.
        m("wrappingAdd") { XPrim("int.wadd", listOf(recv, arg(0, TInt)), TInt) }
        m("wrappingSub") { XPrim("int.wsub", listOf(recv, arg(0, TInt)), TInt) }
        m("wrappingMul") { XPrim("int.wmul", listOf(recv, arg(0, TInt)), TInt) }
        each("checkedAdd", "checkedSub", "checkedMul") {
            val op = name.removePrefix("checked").lowercase()
            val (la, a) = temp(recv, "a"); val (lb, b) = temp(arg(0, TInt), "b")
            val ty = TNullable(TInt)
            XBlock(listOf(la, lb), XIf(XPrim("int.o$op", listOf(a, b), TBool), XNull(ty), retype(box(XPrim("int.w$op", listOf(a, b), TInt)), ty), ty))
        }
        m("toHex", "hex") { rt("nv_format", TStr, recv, XSym("nv_desc_int"), XStr("x")) }
        m("toBinary") { rt("nv_format", TStr, recv, XSym("nv_desc_int"), XStr("b")) }
        m("inRadix", "toRadix") { rt("nv_int_in_radix", TStr, recv, arg(0, TInt)) }
        // What `%` gives in C and Java: left of the division that rounds towards zero, with the sign of this number.
        m("remainder", "rem", "truncatedRem") { rt("nv_int_remainder", TInt, recv, arg(0, TInt)) }
    } }

    private val float: Members = with(e) { Members {
        m("toInt", "truncate") { XConv(Conv.FLOAT_TO_INT, recv, TInt) }
        m("toFloat") { recv }
        m("abs") { rt("fabs", TFloat, recv) }
        // C's function of the same name.
        each("sqrt", "floor", "ceil", "round", "trunc", "sin", "cos", "tan", "exp", "log") { rt(name, TFloat, recv) }
        m("pow") { rt("pow", TFloat, recv, arg(0, TFloat)) }
        m("isNaN", "isNan") { XBin(BinaryOp.NEQ, recv, recv, TBool, null) }
        m("isInfinite") { XBin(BinaryOp.EQ, rt("fabs", TFloat, recv), XFloat(Double.POSITIVE_INFINITY), TBool, null) }
        m("format") { rt("nv_format", TStr, word(recv), XSym("nv_desc_float"), arg(0, TStr)) }
        m("toFixed") {
            rt("nv_format", TStr, word(recv), XSym("nv_desc_float"),
                XBin(BinaryOp.PLUS, XBin(BinaryOp.PLUS, XStr("."), toStr(arg(0, TInt)), TStr, null), XStr("f"), TStr, null))
        }
    } }

    private val char: Members = with(e) { Members {
        m("toInt", "code", "codePoint") { retype(recv, TInt) }
        m("isDigit") { rt("nv_char_is_digit", TBool, retype(recv, TInt)) }
        m("isLetter", "isAlpha") { rt("nv_char_is_letter", TBool, retype(recv, TInt)) }
        m("isWhitespace", "isSpace") { rt("nv_char_is_space", TBool, retype(recv, TInt)) }
        m("isUpper") { rt("nv_char_is_upper", TBool, retype(recv, TInt)) }
        m("isLower") { rt("nv_char_is_lower", TBool, retype(recv, TInt)) }
        m("toUpper", "upper") { retype(rt("nv_char_to_upper", TInt, retype(recv, TInt)), TChar) }
        m("toLower", "lower") { retype(rt("nv_char_to_lower", TInt, retype(recv, TInt)), TChar) }
    } }

    private val bool: Members = Members {
        m("toInt") { XIf(recv, XInt(1), XInt(0), TInt) }
    }

    /** An error value, whatever its type. */
    private val any: Members = with(e) { Members {
        m("message", "description", "msg") { rt("nv_error_message", TStr, recv) }
        m("typeName") { rt("nv_type_name", TStr, recv) }
    } }

    private val result: Members = with(e) { Members {
        fun On.ok() = (t as TResult).ok
        fun On.error() = (t as TResult).err
        /** The word a Result holds: its value, or its error. */
        fun held(r: X) = XLoad(r, Layout.RESULT_VALUE)
        m("isOk") { XNot(isErr(recv)) }
        m("isErr") { isErr(recv) }
        m("unwrap", "expect") {
            val (l, r) = temp(recv, "res")
            XBlock(listOf(l, SIf(isErr(r), listOf(SExpr(panicX(rt("nv_error_message", TStr, unword(held(r), TAny))))), emptyList())), unword(held(r), ok()))
        }
        m("unwrapOr") { val (l, r) = temp(recv, "res"); XBlock(listOf(l), XIf(isErr(r), arg(0, ok()), unword(held(r), ok()), ok())) }
        m("value", "ok") { val (l, r) = temp(recv, "res"); val ty = TNullable(ok()); XBlock(listOf(l), XIf(isErr(r), XNull(ty), retype(box(unword(held(r), ok())), ty), ty)) }
        m("error", "err") { val (l, r) = temp(recv, "res"); val ty = TNullable(error()); XBlock(listOf(l), XIf(isErr(r), retype(box(fromAny(unword(held(r), TAny), error())), ty), XNull(ty), ty)) }
    } }

    /** The names an array has. What gives a sequence pulls nothing; what gives a value pulls only as far as it must. */
    private val seq: Members = with(e) { Members {
        fun On.all() = rt("nv_gen_take", TArray(el), recv, XInt(Long.MAX_VALUE), descOf(el))
        m("next") { rt("nv_gen_next", TNullable(el), recv) }
        m("first") { if (none()) rt("nv_gen_next", TNullable(el), recv) else rt("nv_gen_find", TNullable(el), recv, fn(0, listOf(el), TBool)) }
        m("map") { val u = meta(); val f = fn(0, listOf(el), u); rt("nv_gen_map", TSeq(u), recv, f, descOf(u)) }
        m("flatMap") { val u = meta(); val f = fn(0, listOf(el), TArray(u)); rt("nv_gen_flat_map", TSeq(u), recv, f, descOf(u)) }
        m("filter", "where") { rt("nv_gen_filter", recv.ty, recv, fn(0, listOf(el), TBool)) }
        m("take", "limit") { rt("nv_gen_limit", recv.ty, recv, arg(0, TInt)) }
        m("drop", "skip") { rt("nv_gen_drop", recv.ty, recv, arg(0, TInt)) }
        m("takeWhile") { rt("nv_gen_take_while", recv.ty, recv, fn(0, listOf(el), TBool)) }
        m("dropWhile", "skipWhile") { rt("nv_gen_drop_while", recv.ty, recv, fn(0, listOf(el), TBool)) }
        m("zip") {
            val other = arg(0)
            val o = when (val ot = other.ty.head()) {
                is TSeq -> other to ot.elem
                is TArray -> rt("nv_gen_from_array", TSeq(ot.elem), other) to ot.elem
                else -> err("zip needs a sequence or an array", span)
            }
            rt("nv_gen_zip", TSeq(TTuple(listOf(el, o.second))), recv, o.first)
        }
        m("enumerate", "enumerated", "indexed") { rt("nv_gen_enumerate", TSeq(TTuple(listOf(TInt, el))), recv) }
        m("chunked", "chunks") { rt("nv_gen_chunked", TSeq(TArray(el)), recv, arg(0, TInt)) }
        m("lazy") { recv }
        m("toArray", "collect", "toList") { all() }
        m("forEach", "each") { rt("nv_gen_each", TUnit, recv, fn(0, listOf(el), TUnit)) }
        m("reduce", "fold") {
            val init = arg(0)
            val acc: Ty = if (init.ty.head() == TInt && el.head() == TFloat) TFloat else init.ty
            unword(rt("nv_gen_reduce", TWord, recv, word(coerce(init, acc, span)), fn(1, listOf(acc, el), acc)), acc)
        }
        m("find") { rt("nv_gen_find", TNullable(el), recv, fn(0, listOf(el), TBool)) }
        m("any") { if (none()) null else rt("nv_gen_any", TBool, recv, fn(0, listOf(el), TBool)) }
        m("all") { if (none()) null else rt("nv_gen_all", TBool, recv, fn(0, listOf(el), TBool)) }
        m("count", "length", "size") { if (none()) rt("nv_gen_count", TInt, recv) else rt("nv_gen_count", TInt, rt("nv_gen_filter", recv.ty, recv, fn(0, listOf(el), TBool))) }
        // Anything else an array can answer needs every value.
        each("sum", "product", "min", "max", "average", "mean", "sorted", "sortedBy", "reversed", "join", "distinct", "contains", "last", "groupBy", "minBy", "maxBy") {
            builtinMethod(all(), name, args, span)
        }
    } }

    private val chan: Members = with(e) { Members {
        m("send") { rt("nv_chan_send", TUnit, recv, word(arg(0, el))) }
        m("receive", "recv") { rt("nv_chan_recv", TNullable(el), recv) }
        m("tryReceive", "tryRecv") { rt("nv_chan_try_recv", TNullable(el), recv) }
        m("close") { rt("nv_chan_close", TUnit, recv) }
        m("isClosed") { rt("nv_chan_is_closed", TBool, recv) }
        m("length", "count") { rt("nv_chan_len", TInt, recv) }
    } }

    private val buffer: Members = with(e) { Members {
        m("length", "len", "count", "size") { if (none()) rt("nv_buffer_len", TInt, recv) else null }
        m("toArray") {
            if (!none()) null
            else if (el is TVec) err("a Buffer<f32x4> has no array form: read its elements, each an f64x4", span)
            else rt("nv_buffer_to_array", TArray(el), recv)
        }
    } }

    private val task: Members = with(e) { Members {
        m("wait", "join", "get", "result") { unword(rt("nv_task_wait", TWord, recv), el) }
        m("isDone") { rt("nv_task_done", TBool, recv) }
    } }

    private val function: Members = with(e) { Members {
        m("call", "invoke") {
            val f = t as TFn
            if (f.params.size != args.size) err("this function takes ${f.params.size} argument(s)", span)
            unword(XCallClosure(recv, f.params.mapIndexed { i, p -> word(arg(i, p)) }), f.ret)
        }
    } }
}
