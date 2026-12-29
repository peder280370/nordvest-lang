package nv.compiler.nir

/**
 * What the compiler knows of the functions of the C runtime besides how to call them: which have
 * an effect that a pure function may not have, which cannot run in a kernel and why, and which
 * have a twin that writes its result to a local. A function is known here by its family, the
 * start of its name (`nv_chan_…`), so a new one of a family needs no line; a new family does.
 *
 * `RuntimeNamesTest` holds every runtime name written in the compiler to a definition in the C files.
 */
internal object Runtime {
    /** Functions that return a `T?` and have a twin `<name>_into(…, nv_word *out) → bool`. */
    val INTO = setOf("nv_map_lookup", "nv_chan_recv", "nv_chan_try_recv", "nv_gen_next")

    private fun concurrent(name: String) = name.startsWith("nv_chan_") || name.startsWith("nv_task_") || name.startsWith("nv_scope_") ||
        name.startsWith("nv_par_") || name == "nv_spawn" || name == "nv_select" || name.startsWith("nv_sleep")

    private fun prints(name: String) = name.startsWith("nv_print") || name == "nv_eprintln"

    /** Null when a pure function may call [name], and otherwise what the call does. */
    fun effect(name: String): String? = when {
        prints(name) -> "prints"
        name.startsWith("nv_read_") -> "reads input"
        concurrent(name) -> "uses tasks or channels"
        name.startsWith("nv_config_") -> "reads the environment"
        name.startsWith("nv_net_") || name.startsWith("nv_tls_") -> "uses the network"
        name.startsWith("nv_signal_") -> "waits for, sends or changes a signal"
        name.startsWith("nv_crypto_random_") -> "takes random bytes from the system"
        name == "nv_exit" -> "exits the program"
        name == "nv_arbitrary" || name == "nv_claim" -> "generates test values"
        name.startsWith("nv_cblock") -> "contains an @c block"
        else -> null
    }

    /** Why a kernel cannot call [name]: what the expression does that a graphics processor has no form for. */
    fun notInKernel(name: String): String = when {
        prints(name) -> "prints"
        name.startsWith("nv_str") || name == "nv_to_str" || name == "nv_float_to_str" -> "uses a string"
        name.startsWith("nv_array") -> "uses an array; a kernel reads a Buffer (Buffer.from(xs) makes one)"
        name.startsWith("nv_map") -> "uses a map"
        name.startsWith("nv_buffer_set") || name == "nv_buffer_new" || name == "nv_buffer_from" -> "changes or makes a Buffer; a kernel only reads them, and what it computes is its element"
        name.startsWith("nv_gpu") -> "holds another gpu expression"
        concurrent(name) -> "uses tasks or channels"
        name == "nv_new" || name.startsWith("nv_alloc") || name == "nv_box" || name.startsWith("nv_tuple") || name == "nv_clone" -> "makes an object; a kernel computes with numbers"
        else -> "calls the runtime's $name, which a kernel has no form for"
    }
}
