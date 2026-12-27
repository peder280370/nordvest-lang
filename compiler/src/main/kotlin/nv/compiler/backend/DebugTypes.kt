package nv.compiler.backend

import nv.compiler.nir.*

/**
 * DWARF descriptions of Nordvest types, as LLVM metadata.
 *
 * A debugger sees every type under the name the language gives it (`int`, `str`, `[int]`,
 * `Counter`), which is a typedef. Behind a reference type the typedef leads to a pointer to a
 * structure named `nv.<type>`: the prefix is how the debugger script (`nv_lldb.py`) recognises a
 * Nordvest heap object, and no C type can carry it. Structures describe the object after its
 * header: the fields of a class, the items of a tuple, the length and storage of an array.
 * Types the runtime keeps to itself (maps, closures, boxes, results, channels) are opaque, and
 * the script asks the runtime to describe them.
 *
 * [node] appends a metadata node and returns its id; [fill] replaces one that was reserved.
 *
 * A struct in a variable is no object but its fields, one after another ([value]): a debugger
 * shows those as it shows a C structure. In a field or an array it is an object like any other.
 */
internal class DebugTypes(private val node: (String) -> Int, private val fill: (Int, String) -> Unit, private val isValue: (ClassInfo) -> Boolean) {
    private val cache = HashMap<String, Int>()
    private val basics = HashMap<String, Int>()

    private fun basic(name: String, bits: Int, encoding: String) = basics.getOrPut("$name/$bits") {
        node("!DIBasicType(name: \"${str(name)}\", size: $bits, encoding: $encoding)")
    }

    private fun typedef(name: String, base: Int) = node("!DIDerivedType(tag: DW_TAG_typedef, name: \"${str(name)}\", baseType: !$base)")
    private fun pointer(base: Int) = node("!DIDerivedType(tag: DW_TAG_pointer_type, baseType: !$base, size: 64)")
    private fun member(name: String, type: Int, word: Int) =
        node("!DIDerivedType(tag: DW_TAG_member, name: \"${str(name)}\", baseType: !$type, size: 64, offset: ${word * 64})")
    private fun struct(name: String, words: Int, members: List<Int>) =
        "!DICompositeType(tag: DW_TAG_structure_type, name: \"${str(name)}\", size: ${words * 64}, elements: !${node(list(members))})"
    private fun list(ids: List<Int>) = ids.joinToString(", ", "!{", "}") { "!$it" }

    /** A pointer with no type behind it: descriptors and other things the runtime owns. */
    val rawPointer: Int get() = cache.getOrPut("raw") { pointer(basic("nv.raw", 8, "DW_ATE_unsigned")) }

    /** The type of a variable of type [ty], or null when a debugger cannot be shown one (no value). */
    fun of(ty: Ty): Int? = if (ty.zonk().repr() == "void") null else type(ty.zonk())

    /** The struct a variable of type [ty] holds as a value, if it does. */
    private fun valueStruct(ty: Ty): TClass? = (ty.zonk().head() as? TClass)?.takeIf { isValue(it.info) }

    /** Bytes and alignment of a field of a struct that is a value, as LLVM lays the aggregate out. */
    private fun extent(ty: Ty): Pair<Int, Int> {
        val s = valueStruct(ty) ?: return if (ty.zonk().head() == TBool) 1 to 1 else 8 to 8
        var at = 0; var align = 1
        for (f in s.info.fields) { val (size, a) = extent(f.ty); at = (at + a - 1) / a * a + size; align = maxOf(align, a) }
        return (at + align - 1) / align * align to align
    }

    /** The type of a variable that holds the struct [ty] itself: its fields where the aggregate has them. */
    fun value(ty: Ty): Int {
        val t = valueStruct(ty) ?: return type(ty.zonk())
        val name = t.show()
        cache["value $name"]?.let { return it }
        val args = t.info.typeParams.zip(t.args).toMap()
        var at = 0
        val members = ArrayList<Int>()
        for (f in t.info.fields) {
            val fty = f.ty.zonk().subst(args)
            val (size, a) = extent(fty)
            at = (at + a - 1) / a * a
            if (!f.name.startsWith("$")) members += node("!DIDerivedType(tag: DW_TAG_member, name: \"${str(f.name)}\", baseType: !${value(fty)}, size: ${size * 8}, offset: ${at * 8})")
            at += size
        }
        return node("!DICompositeType(tag: DW_TAG_structure_type, name: \"${str(name)}\", size: ${extent(t).first * 8}, elements: !${node(list(members))})").also { cache["value $name"] = it }
    }

    /**
     * A field, array element or tuple item occupies a 64-bit word whatever its type. The same
     * description serves there: every scalar but `bool` is a word already, and a `bool` is the low
     * byte of its word (debuggers have no 64-bit boolean; the targets are little-endian).
     */
    private fun type(ty: Ty): Int {
        val t = ty.head()
        val name = t.show()
        val key = name
        cache[key]?.let { return it }
        // Scalars: a typedef over the machine type, so the debugger shows the Nordvest name.
        val scalar = when (t) {
            TInt, is TMeta -> basic("int", 64, "DW_ATE_signed")
            TFloat -> basic("float", 64, "DW_ATE_float")
            TBool -> basic("bool", 8, "DW_ATE_boolean")
            TChar -> typedef("nv.char", basic("char", 64, "DW_ATE_unsigned"))
            TWord -> basic("word", 64, "DW_ATE_unsigned")
            is TParam -> typedef("nv.tparam", basic("word", 64, "DW_ATE_unsigned"))
            is TEnum -> node("!DICompositeType(tag: DW_TAG_enumeration_type, name: \"${str("nv." + t.info.name)}\", baseType: !${basic("int", 64, "DW_ATE_signed")}, size: 64, " +
                "elements: !${node(list(t.info.cases.mapIndexed { i, c -> node("!DIEnumerator(name: \"${str(c)}\", value: $i)") }))})")
            is TPtr -> pointer(basic(t.source, when (t.llvm) { "i8" -> 8; "i16" -> 16; "i32", "float" -> 32; else -> 64 },
                if (t.isFloat) "DW_ATE_float" else if (t.elem[0] == 'u') "DW_ATE_unsigned" else "DW_ATE_signed"))
            is TVec -> node("!DICompositeType(tag: DW_TAG_array_type, baseType: !${type(t.elem)}, size: ${t.lanes * 64}, flags: DIFlagVector, " +
                "elements: !${node("!{${"!" + node("!DISubrange(count: ${t.lanes})")}}")})")
            TRaw -> rawPointer
            else -> null
        }
        if (scalar != null) return typedef(name, scalar).also { cache[key] = it }
        // References. The typedef is registered before the structure is built: a class may refer to itself.
        val body = node("PLACEHOLDER")
        val id = typedef(name, pointer(body))
        cache[key] = id
        val int = type(TInt)
        fill(body, when (t) {
            TStr -> struct("nv.str", 3, listOf(member("len", int, 2),
                node("!DIDerivedType(tag: DW_TAG_member, name: \"data\", baseType: !${node("!DICompositeType(tag: DW_TAG_array_type, baseType: !${basic("nv.byte", 8, "DW_ATE_unsigned_char")}, " +
                    "elements: !${node("!{${"!" + node("!DISubrange(count: -1)")}}")})")}, offset: ${Layout.STR_DATA * 64})")))
            is TArray -> struct("nv.$name", 6, listOf(member("len", int, 2), member("cap", int, 3), member("data", pointer(type(t.elem)), 4)))
            is TTuple -> struct("nv.$name", 4 + t.items.size, t.items.mapIndexed { i, item -> member(t.names.getOrNull(i) ?: "$i", type(item), 4 + i) })
            is TClass -> {
                val args = t.info.typeParams.zip(t.args).toMap()
                val fields = t.info.fields.withIndex().filter { !it.value.name.startsWith("$") }
                struct("nv.$name", 2 + t.info.fields.size, fields.map { (i, f) -> member(f.name, type(f.ty.zonk().subst(args)), 2 + i) })
            }
            else -> "!DICompositeType(tag: DW_TAG_structure_type, name: \"${str("nv.$name")}\", flags: DIFlagFwdDecl)"
        })
        return id
    }

    companion object {
        /** A metadata string: anything outside printable ASCII is written as escaped UTF-8 bytes. */
        fun str(s: String): String {
            val sb = StringBuilder()
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xFF
                if (c in 0x20..0x7E && c != '"'.code && c != '\\'.code) sb.append(c.toChar()) else sb.append('\\').append("%02X".format(c))
            }
            return sb.toString()
        }
    }
}
