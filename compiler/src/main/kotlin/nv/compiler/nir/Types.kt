package nv.compiler.nir

import nv.compiler.parser.Decl
import nv.compiler.parser.Expr

/**
 * Semantic types used by the elaborator and the back end.
 *
 * Every type has one machine representation ([repr]) that does not depend on
 * how generic parameters are instantiated:
 *
 *   int, char, enum, type parameter   i64     (a type parameter is a raw word)
 *   float                             double
 *   bool                              i1
 *   unit, never                       no value
 *   everything else                   ptr to a heap object with an NvHeader
 *
 * `T?` is always a pointer. Where T is a reference it is that reference or null; otherwise it is null or
 * an NvBox holding the value as a word (`optKind` in Elaborator.kt).
 */
sealed class Ty

object TInt : Ty()
object TFloat : Ty()
object TBool : Ty()
object TStr : Ty()
object TChar : Ty()
object TUnit : Ty()
object TNever : Ty()
/** Any heap object: the built-in `Error` and other dynamically typed references. */
object TAny : Ty()
/** A raw 64-bit word whose meaning the surrounding node knows. */
object TWord : Ty()
/** Raw pointer to something the runtime owns (descriptors, type infos, C data). */
object TRaw : Ty()

data class TNullable(val inner: Ty) : Ty()
data class TArray(val elem: Ty) : Ty()
data class TMap(val key: Ty, val value: Ty) : Ty()
data class TTuple(val items: List<Ty>, val names: List<String?> = items.map { null }) : Ty()
data class TFn(val params: List<Ty>, val ret: Ty) : Ty()
data class TResult(val ok: Ty, val err: Ty) : Ty()
data class TClass(val info: ClassInfo, val args: List<Ty> = emptyList()) : Ty()
data class TEnum(val info: EnumInfo) : Ty()
data class TParam(val name: String, val owner: Any? = null) : Ty()
data class TSeq(val elem: Ty) : Ty()
data class TChan(val elem: Ty) : Ty()
data class TTask(val elem: Ty) : Ty()
/**
 * `ptr<T>`: an address outside the managed heap. [elem] is the machine type it points at:
 * i8, u8, i16, i32, u32, i64, f32 or f64. Only usable inside `unsafe`.
 */
data class TPtr(val elem: String) : Ty() {
    val isFloat get() = elem[0] == 'f'
    val llvm get() = when (elem) { "i8", "u8" -> "i8"; "i16" -> "i16"; "i32", "u32" -> "i32"; "f32" -> "float"; "f64" -> "double"; else -> "i64" }
    val source get() = when (elem) { "u8" -> "byte"; "i8" -> "int8"; "i16" -> "int16"; "i32" -> "int32"; "u32" -> "uint32"; "f32" -> "float32"; "f64" -> "float"; else -> "int" }
}
/** A SIMD vector of [lanes] floats or ints (`f64x4`, `i64x2`): an LLVM vector, never a heap object. */
data class TVec(val float: Boolean, val lanes: Int) : Ty() {
    val elem: Ty get() = if (float) TFloat else TInt
    val lane get() = if (float) "double" else "i64"
    val llvm get() = "<$lanes x $lane>"
    val name get() = (if (float) "f64x" else "i64x") + lanes
    /** Suffix of LLVM intrinsic names for this type, such as v4f64. */
    val mangled get() = "v$lanes" + (if (float) "f64" else "i64")
}

/**
 * `Buffer<f32>`, `Buffer<i32>`, `Buffer<f32x4>`: packed numbers of 32 bits in memory that a graphics
 * processor can share. [elem] is what an element is when read: `float`, `int` or `f64x4`.
 */
data class TBuffer(val elem: Ty) : Ty() {
    val kind get() = when (elem) { TFloat -> "f32"; TInt -> "i32"; else -> "f32x4" }
    /** The runtime's number for the kind: NV_B_F32 and so on. */
    val code get() = when (elem) { TFloat -> 0L; TInt -> 1L; else -> 2L }
}

/** Inference variable. */
class TMeta(val id: Int) : Ty() {
    var ref: Ty? = null
    /** Set when the variable was created for a numeric literal context. */
    var numeric = false
    override fun toString() = "?$id"
}

enum class ClassKind { CLASS, STRUCT, RECORD, INTERFACE, SEALED, VARIANT }

class FieldInfo(val name: String, var ty: Ty, val mutable: Boolean, val default: Expr?, @Suppress("unused") val isCtorParam: Boolean) {
    /** Who may read and write it from outside its file. The payload of a variant is always public. */
    var visibility = nv.compiler.parser.Visibility.PUBLIC
    var lazyInit: Expr? = null
    var hidden = false
    /** `weak`: a way back to what the object belongs to, and no part of its value: not shown, compared or hashed with it. */
    var weak = false
}

class ClassInfo(val name: String, val kind: ClassKind, val typeParams: List<String>, val decl: Decl?) {
    var parent: ClassInfo? = null
    val interfaces = mutableListOf<ClassInfo>()
    /** All instance fields, inherited ones first. Index = slot in the object. */
    val fields = mutableListOf<FieldInfo>()
    val methods = LinkedHashMap<String, MutableList<FnInfo>>()
    val statics = LinkedHashMap<String, MutableList<FnInfo>>()
    val properties = LinkedHashMap<String, FnInfo>()
    val setters = LinkedHashMap<String, FnInfo>()
    val subclasses = mutableListOf<ClassInfo>()
    val variants = mutableListOf<ClassInfo>()
    val derives = mutableSetOf<String>()
    var annotations: List<nv.compiler.parser.Annotation> = emptyList()
    var ctorParamCount = 0
    var isNewtype = false
    /** The package and module the type is declared in (`Elaborator.scopeOf`). */
    var home = ""
    /** Its descriptor is in another module of the build. */
    var external = false
    /** A type of the library in a build of several modules: each defines the descriptor, whole, and the linker keeps one. */
    var shared = false
    /** Not to be seen outside the module: a type that a compiled package does not export. */
    var hidden = false
    /** The type's name in symbols: with where it is declared, so two modules may each have a `Parser`. */
    val sym get() = if (home.isEmpty()) name else "$home.$name"
    val llvmName get() = "nv.T.$sym"
    val isValueType get() = kind == ClassKind.STRUCT
    val isOpen get() = kind == ClassKind.INTERFACE || kind == ClassKind.SEALED || subclasses.isNotEmpty()

    fun fieldIndex(n: String) = fields.indexOfFirst { it.name == n && !it.hidden }
    /** The interfaces as the class names them, with their type arguments in terms of its own parameters. */
    val implemented = mutableListOf<TClass>()

    fun isSubclassOf(other: ClassInfo): Boolean {
        var c: ClassInfo? = this
        while (c != null) {
            if (c === other) return true
            if (c.interfaces.any { it === other || it.isSubclassOf(other) }) return true
            c = c.parent
        }
        return false
    }
    fun findMethods(n: String): List<FnInfo> {
        var c: ClassInfo? = this
        while (c != null) {
            c.methods[n]?.let { return it }
            c = c.parent
        }
        for (i in allInterfaces()) i.methods[n]?.let { return it }
        return emptyList()
    }
    fun findProperty(n: String): FnInfo? {
        var c: ClassInfo? = this
        while (c != null) { c.properties[n]?.let { return it }; c = c.parent }
        for (i in allInterfaces()) i.properties[n]?.let { return it }
        return null
    }
    fun findSetter(n: String): FnInfo? {
        var c: ClassInfo? = this
        while (c != null) { c.setters[n]?.let { return it }; c = c.parent }
        return null
    }
    fun allInterfaces(): List<ClassInfo> {
        val out = LinkedHashSet<ClassInfo>()
        fun add(i: ClassInfo) { if (out.add(i)) i.interfaces.forEach(::add) }
        var c: ClassInfo? = this
        while (c != null) { c.interfaces.forEach(::add); c = c.parent }
        return out.toList()
    }
    override fun toString() = name
}

class EnumInfo(val name: String, val cases: List<String>, @Suppress("unused") val rawType: Ty?, val decl: Decl?) {
    val rawValues = mutableListOf<Expr?>()
    var home = ""
    var external = false
    var shared = false
    var hidden = false
    val llvmName get() = "nv.E." + (if (home.isEmpty()) name else "$home.$name")
    override fun toString() = name
}

class ParamInfo(val name: String, var ty: Ty, val default: Expr?, val variadic: Boolean = false)

class FnInfo(
    val name: String,
    var llvmName: String,
    val typeParams: List<String>,
    val params: List<ParamInfo>,
    var ret: Ty,
    val owner: ClassInfo?,
    val decl: Any?,
) {
    /** Symbol of a C function to call instead of a body. */
    var cSymbol: String? = null
    /** True when [cSymbol] follows the C ABI (C strings) rather than the runtime's. */
    var foreignAbi = false
    var isStatic = false
    var throws: Ty? = null
    var isSequence = false
    var body: Fn? = null
    var elaborated = false
    var inProgress = false
    var isAbstract = false
    var isTest = false
    /** Declared `pure`: no effect on the world outside what it is given. Checked by [Purity]. */
    var isPure = false
    /** For a function without a body that states a contract: the C function itself, which this one checks and calls. */
    var unchecked: FnInfo? = null
    var testName: String? = null
    /** Its body is in another module of the build: a compiled package's, or in a package's own module the program's. Called by its symbol. */
    var external = false
    /** Not to be seen outside the module it is emitted in: what a compiled package does not export, and its copies of the library's code. */
    var hidden = false
    /**
     * Returns a `T?` that would be a box (of a number, a bool, a char) and is called somewhere that takes the result
     * apart at once: the emitter then writes the function a second time as `<name>$into(…, ptr out) → i1`, which
     * allocates nothing, and such a call goes there.
     */
    var into = false
    val hasSelf get() = owner != null && !isStatic
    /** Hidden descriptor parameters: one per type parameter of the function. */
    @Suppress("unused") val descParams get() = typeParams
    override fun toString() = if (owner != null) "$owner.$name" else name
}

// ── operations on types ───────────────────────────────────────────────────

fun Ty.zonk(): Ty = when (this) {
    is TMeta -> ref?.zonk()?.also { ref = it } ?: this
    is TNullable -> TNullable(inner.zonk())
    is TArray -> TArray(elem.zonk())
    is TMap -> TMap(key.zonk(), value.zonk())
    is TTuple -> TTuple(items.map { it.zonk() }, names)
    is TFn -> TFn(params.map { it.zonk() }, ret.zonk())
    is TResult -> TResult(ok.zonk(), err.zonk())
    is TClass -> if (args.isEmpty()) this else TClass(info, args.map { it.zonk() })
    is TSeq -> TSeq(elem.zonk())
    is TChan -> TChan(elem.zonk())
    is TTask -> TTask(elem.zonk())
    else -> this
}

/** Head of the type with inference variables resolved one level. */
fun Ty.head(): Ty { var t = this; while (t is TMeta) t = t.ref ?: return t; return t }

fun Ty.subst(map: Map<String, Ty>): Ty = if (map.isEmpty()) this else when (this) {
    is TParam -> map[name] ?: this
    is TMeta -> ref?.subst(map) ?: this
    is TNullable -> TNullable(inner.subst(map))
    is TArray -> TArray(elem.subst(map))
    is TMap -> TMap(key.subst(map), value.subst(map))
    is TTuple -> TTuple(items.map { it.subst(map) }, names)
    is TFn -> TFn(params.map { it.subst(map) }, ret.subst(map))
    is TResult -> TResult(ok.subst(map), err.subst(map))
    is TClass -> if (args.isEmpty()) this else TClass(info, args.map { it.subst(map) })
    is TSeq -> TSeq(elem.subst(map))
    is TChan -> TChan(elem.subst(map))
    is TTask -> TTask(elem.subst(map))
    else -> this
}

fun Ty.show(): String = when (val t = head()) {
    TInt -> "int"; TFloat -> "float"; TBool -> "bool"; TStr -> "str"; TChar -> "char"
    TUnit -> "()"; TNever -> "never"; TAny -> "Error"; TWord -> "<word>"; TRaw -> "<raw>"
    is TNullable -> "${t.inner.show()}?"
    is TArray -> "[${t.elem.show()}]"
    is TMap -> "[${t.key.show()}: ${t.value.show()}]"
    is TTuple -> "(${t.items.joinToString(", ") { it.show() }})"
    is TFn -> "(${t.params.joinToString(", ") { it.show() }}) → ${t.ret.show()}"
    is TResult -> if (t.err.head() == TAny) "Result<${t.ok.show()}>" else "Result<${t.ok.show()}, ${t.err.show()}>"
    is TClass -> if (t.args.isEmpty()) t.info.name else "${t.info.name}<${t.args.joinToString(", ") { it.show() }}>"
    is TEnum -> t.info.name
    is TParam -> t.name
    is TSeq -> "Sequence<${t.elem.show()}>"
    is TChan -> "Channel<${t.elem.show()}>"
    is TTask -> "Task<${t.elem.show()}>"
    is TPtr -> "ptr<${t.source}>"
    is TVec -> t.name
    is TBuffer -> "Buffer<${t.kind}>"
    is TMeta -> "_"
}

/** LLVM type of a value of this type; "void" when it carries no value. */
fun Ty.repr(): String = when (val t = head()) {
    TInt, TChar, TWord, is TEnum, is TParam -> "i64"
    TFloat -> "double"
    TBool -> "i1"
    TUnit, TNever -> "void"
    is TVec -> t.llvm
    is TMeta -> if (t.numeric) "i64" else "i64"
    else -> "ptr"
}

@Suppress("unused") val Ty.isRef get() = repr() == "ptr"
val Ty.isNumeric get() = head().let { it == TInt || it == TFloat }
fun Ty.isStruct() = (head() as? TClass)?.info?.isValueType == true

fun occurs(m: TMeta, t: Ty): Boolean = when (val h = t.head()) {
    is TMeta -> h === m
    is TNullable -> occurs(m, h.inner)
    is TArray -> occurs(m, h.elem)
    is TMap -> occurs(m, h.key) || occurs(m, h.value)
    is TTuple -> h.items.any { occurs(m, it) }
    is TFn -> h.params.any { occurs(m, it) } || occurs(m, h.ret)
    is TResult -> occurs(m, h.ok) || occurs(m, h.err)
    is TClass -> h.args.any { occurs(m, it) }
    is TSeq -> occurs(m, h.elem)
    is TChan -> occurs(m, h.elem)
    is TTask -> occurs(m, h.elem)
    else -> false
}

/** Structural unification. Returns false, leaving partial bindings, when the types differ. */
fun unify(a0: Ty, b0: Ty): Boolean {
    val a = a0.head(); val b = b0.head()
    if (a === b) return true
    if (a is TMeta) { if (occurs(a, b)) return false; if (a.numeric && b !is TMeta && !b.isNumeric) return false; a.ref = b; if (b is TMeta && a.numeric) b.numeric = true; return true }
    if (b is TMeta) return unify(b, a)
    if (a == TNever || b == TNever) return true
    return when {
        a is TNullable && b is TNullable -> unify(a.inner, b.inner)
        a is TArray && b is TArray -> unify(a.elem, b.elem)
        a is TMap && b is TMap -> unify(a.key, b.key) && unify(a.value, b.value)
        a is TTuple && b is TTuple -> a.items.size == b.items.size && a.items.zip(b.items).all { (x, y) -> unify(x, y) }
        a is TFn && b is TFn -> a.params.size == b.params.size && a.params.zip(b.params).all { (x, y) -> unify(x, y) } && unify(a.ret, b.ret)
        a is TResult && b is TResult -> unify(a.ok, b.ok) && (unify(a.err, b.err) || a.err.head() == TAny || b.err.head() == TAny)
        a is TClass && b is TClass -> a.info === b.info && a.args.size == b.args.size && a.args.zip(b.args).all { (x, y) -> unify(x, y) }
        a is TEnum && b is TEnum -> a.info === b.info
        a is TParam && b is TParam -> a.name == b.name
        a is TSeq && b is TSeq -> unify(a.elem, b.elem)
        a is TChan && b is TChan -> unify(a.elem, b.elem)
        a is TTask && b is TTask -> unify(a.elem, b.elem)
        else -> a == b
    }
}
