"""Shows Nordvest values in lldb the way the language writes them.

Load it with `command script import <this file>`; `nv debug` does so by itself, and
`nv debug --script` prints where the file is, for an editor's debugger settings.

The compiler (`nv build -g`) describes every reference type as a typedef, named as the
language names the type, of a pointer to a structure whose name starts with `nv.`. That prefix
is what the functions here look for. Strings are read from memory. Everything else is described
by the program itself: the runtime function `nv_debug_describe` is called in the stopped process
and gives the text `print` would. This means the process must be alive (not a core file), and
that a `toString` the program defines runs when its objects are shown.
"""

import lldb

MAX_TEXT = 200        # longest summary shown, in characters
MAX_ITEMS = 1000      # most array elements listed


def _pointee(sbtype):
    """Name of the `nv.` structure a Nordvest reference type points to, or None."""
    if not sbtype.IsTypedefType():
        return None
    target = sbtype.GetCanonicalType()
    if not target.IsPointerType():
        return None
    name = target.GetPointeeType().GetName() or ""
    if name.startswith("struct "):
        name = name[7:]
    return name if name.startswith("nv.") else None


def _alias(sbtype, wanted):
    """True when the typedef [sbtype] stands for the marker typedef [wanted]."""
    for _ in range(4):
        if not sbtype.IsTypedefType():
            return False
        if sbtype.GetName() == wanted:
            return True
        sbtype = sbtype.GetTypedefedType()
    return False


def is_str(sbtype, _dict):
    return _pointee(sbtype) == "nv.str"


def is_array(sbtype, _dict):
    return (_pointee(sbtype) or "").startswith("nv.[") and sbtype.GetCanonicalType().GetPointeeType().GetNumberOfFields() == 3


def is_ref(sbtype, _dict):
    name = _pointee(sbtype)
    return name is not None and name != "nv.str"


def is_char(sbtype, _dict):
    return _alias(sbtype, "nv.char")


def is_type_param(sbtype, _dict):
    return _alias(sbtype, "nv.tparam")


def _clip(text):
    return text if len(text) <= MAX_TEXT else text[:MAX_TEXT] + "…"


def _call(valobj, expression):
    """Runs a runtime function in the stopped process and returns the C string it gives, or None."""
    process = valobj.GetProcess()
    if not process.IsValid() or process.GetState() != lldb.eStateStopped:
        return None
    options = lldb.SBExpressionOptions()
    options.SetLanguage(lldb.eLanguageTypeC)
    options.SetIgnoreBreakpoints(True)
    options.SetUnwindOnError(True)
    options.SetTryAllThreads(False)
    options.SetTimeoutInMicroSeconds(2000000)
    options.SetSuppressPersistentResult(True)
    frame = valobj.GetFrame()
    scope = frame if frame.IsValid() else valobj.GetTarget()
    result = scope.EvaluateExpression(expression, options)
    if not result.IsValid() or result.GetError().Fail():
        return None
    error = lldb.SBError()
    text = process.ReadCStringFromMemory(result.GetValueAsUnsigned(0), 4 * MAX_TEXT + 8, error)
    return text if error.Success() else None


def str_summary(valobj, _dict):
    address = valobj.GetValueAsUnsigned(0)
    if address == 0:
        return "nil"
    process = valobj.GetProcess()
    error = lldb.SBError()
    length = process.ReadUnsignedFromMemory(address + 16, 8, error)
    if error.Fail():
        return "<unreadable>"
    shown = min(length, 4 * MAX_TEXT)
    data = process.ReadMemory(address + 24, shown, error) if shown > 0 else b""
    if error.Fail():
        return "<unreadable>"
    text = bytes(data).decode("utf-8", "replace")
    return '"' + _clip(text).replace("\\", "\\\\").replace('"', '\\"') + '"' + ("" if shown == length else "…")


def ref_summary(valobj, _dict):
    address = valobj.GetValueAsUnsigned(0)
    if address == 0:
        return "nil"
    text = _call(valobj, "(const char *)nv_debug_describe((void *)%d)" % address)
    return _clip(text) if text is not None else "0x%x" % address


def char_summary(valobj, _dict):
    code = valobj.GetValueAsUnsigned(0)
    try:
        return "'%s'" % chr(code)
    except (ValueError, OverflowError):
        return "U+%X" % code


def type_param_summary(valobj, _dict):
    """A value whose type is a type parameter: the function's hidden descriptor says what it is."""
    word = valobj.GetValueAsUnsigned(0)
    frame = valobj.GetFrame()
    descriptor = frame.FindVariable("$d." + valobj.GetTypeName()) if frame.IsValid() else None
    if descriptor is not None and descriptor.IsValid() and descriptor.GetValueAsUnsigned(0) != 0:
        text = _call(valobj, "(const char *)nv_debug_describe_word((long long)%d, (void *)%d)" % (word, descriptor.GetValueAsUnsigned(0)))
        if text is not None:
            return _clip(text)
    return "0x%x" % word


class ArrayItems:
    """Lists the elements of an array as its children."""

    def __init__(self, valobj, _dict):
        self.valobj = valobj
        self.count = 0
        self.data = None
        self.item = None

    def update(self):
        self.count = 0
        if self.valobj.GetValueAsUnsigned(0) == 0:
            return False
        array = self.valobj.Dereference()
        self.count = min(array.GetChildMemberWithName("len").GetValueAsUnsigned(0), MAX_ITEMS)
        self.data = array.GetChildMemberWithName("data")
        self.item = self.data.GetType().GetPointeeType()
        return False

    def num_children(self):
        return self.count

    def has_children(self):
        return self.count > 0

    def get_child_index(self, name):
        try:
            return int(name.strip("[]"))
        except ValueError:
            return -1

    def get_child_at_index(self, index):
        if index < 0 or index >= self.count:
            return None
        return self.data.CreateChildAtOffset("[%d]" % index, 8 * index, self.item)


def __lldb_init_module(debugger, _dict):
    category = debugger.CreateCategory("nordvest")
    callback = lldb.eFormatterMatchCallback
    quiet = lldb.eTypeOptionHideValue | lldb.eTypeOptionCascade

    def summary(recognizer, function, options):
        category.AddTypeSummary(
            lldb.SBTypeNameSpecifier("nv_lldb." + recognizer, callback),
            lldb.SBTypeSummary.CreateWithFunctionName("nv_lldb." + function, options))

    summary("is_str", "str_summary", quiet | lldb.eTypeOptionHideChildren)
    summary("is_ref", "ref_summary", quiet)
    summary("is_char", "char_summary", quiet)
    summary("is_type_param", "type_param_summary", quiet)
    category.AddTypeSynthetic(
        lldb.SBTypeNameSpecifier("nv_lldb.is_array", callback),
        lldb.SBTypeSynthetic.CreateWithClassName("nv_lldb.ArrayItems"))
    category.SetEnabled(True)
