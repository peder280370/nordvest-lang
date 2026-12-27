package nv.compiler.nir

/**
 * Where things are in the runtime's objects, in 8-byte words from the start of the object. The
 * structs are in nv_runtime.h; these are their `offsetof`, and `LayoutTest` holds each to its
 * struct by compiling the header. Change a struct there and its line here together.
 */
object Layout {
    /** `NvObj.fields`: what follows the header `{ rc, type }` of every object. */
    const val FIELDS = 2
    /** `NvStr.data`: the bytes, after the length. */
    const val STR_DATA = 3
    /** `NvArray.len` and `NvArray.data`. */
    const val ARRAY_LEN = 2
    const val ARRAY_CAP = 3
    const val ARRAY_DATA = 4
    /** `NvBox.value`: what a `T?` of a number holds, and an error value of any type. */
    const val BOX_VALUE = 2
    /** `NvCell.value`: a variable that a closure shares. */
    const val CELL_VALUE = 2
    /** `NvResult.is_err`, and `NvResult.value`: the value or the error. */
    const val RESULT_IS_ERR = 2
    const val RESULT_VALUE = 3
    /** `NvTuple.items`. */
    const val TUPLE_ITEMS = 4
    /** `NvClosure.fn` and `NvClosure.caps`. */
    const val CLOSURE_FN = 2
    const val CLOSURE_CAPTURES = 4
    /** `NvType` and `NvFrame` as LLVM writes them. */
    const val TYPE = "{ ptr, ptr, i64, i64, ptr, ptr, ptr, i64, ptr }"
    const val FRAME = "{ ptr, ptr, i32 }"
}
