package nv.compiler.parser

import nv.compiler.lexer.SourceSpan

sealed class Node { abstract val span: SourceSpan }

// ─── Top-level ────────────────────────────────────────────────────────────

data class SourceFile(
    override val span: SourceSpan,
    val sourcePath: String,
    val module: ModuleDecl?,
    val imports: List<ImportDecl>,
    val declarations: List<Decl>,
    /** The doc comment in front of `module` or the first `import`, describing the file. */
    val docComment: String? = null,
) : Node()

// ─── Shared helper types ──────────────────────────────────────────────────

data class QualifiedName(
    override val span: SourceSpan,
    val parts: List<String>,
) : Node() {
    val text: String get() = parts.joinToString(".")
}

enum class Visibility { PUBLIC, PACKAGE, FILE_PRIVATE }

data class TypeParam(val name: String, val bound: TypeNode?, val span: SourceSpan)
data class WhereConstraint(val typeName: QualifiedName, val bound: TypeNode, val span: SourceSpan)
data class Param(val name: String, val type: TypeNode, val default: Expr?, val isVariadic: Boolean, val span: SourceSpan)
data class ConstructorParam(val visibility: Visibility, val name: String, val type: TypeNode, val default: Expr?, val span: SourceSpan, val annotations: List<Annotation> = emptyList())

sealed class Binding : Node()
data class IdentBinding(override val span: SourceSpan, val name: String) : Binding()
data class TupleBinding(override val span: SourceSpan, val names: List<String>) : Binding()

data class Annotation(override val span: SourceSpan, val name: String, val args: List<AnnotationArg>) : Node()
data class AnnotationArg(val name: String?, val value: AnnotationArgValue, val span: SourceSpan)
sealed class AnnotationArgValue : Node()
data class AnnotationStrValue(override val span: SourceSpan, val value: String) : AnnotationArgValue()
data class AnnotationBoolValue(override val span: SourceSpan, val value: Boolean) : AnnotationArgValue()
data class AnnotationIdentValue(override val span: SourceSpan, val name: QualifiedName) : AnnotationArgValue()
data class AnnotationIntValue(override val span: SourceSpan, val text: String) : AnnotationArgValue()

// ─── Declarations ─────────────────────────────────────────────────────────

sealed class Decl : Node()

data class ModuleDecl(override val span: SourceSpan, val name: QualifiedName) : Decl()
data class ImportDecl(override val span: SourceSpan, val isPub: Boolean, val name: QualifiedName, val alias: String?) : Decl()

data class FunctionDecl(
    override val span: SourceSpan,
    val docComment: String?,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val typeParams: List<TypeParam>,
    val params: List<Param>,
    val returnType: TypeNode?,
    val throwsType: TypeNode?,
    val body: List<Stmt>,
    /** Conditions checked on entry, in source order. */
    val requires: List<Contract> = emptyList(),
    /** Conditions checked on every return; `result` names the value returned. */
    val ensures: List<Contract> = emptyList(),
    /** Uses of the function that must hold; run by `nv test`. */
    val examples: List<Example> = emptyList(),
) : Decl()

/** One clause that states a condition: `requires`, `ensures`, `invariant`, `decreases` (there the "condition" is the measure). */
data class Contract(override val span: SourceSpan, val condition: Expr) : Node()

/**
 * An `example` clause: a use of the function that must hold. On one line it is the condition
 * alone; as a block, [setup] runs first and the block's last line is the condition.
 */
data class Example(override val span: SourceSpan, val setup: List<Stmt>, val condition: Expr) : Node()

data class FunctionSignatureDecl(
    override val span: SourceSpan,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val typeParams: List<TypeParam>,
    val params: List<Param>,
    val returnType: TypeNode?,
    val throwsType: TypeNode?,
    /** Clauses in an indented block under a declaration that has no body (`@extern`, an interface method). */
    val requires: List<Contract> = emptyList(),
    val ensures: List<Contract> = emptyList(),
    val examples: List<Example> = emptyList(),
) : Decl()

/** A claim at the top level of a file, `∀ x ∈ xs: p`: a law, which `nv test` runs. */
data class LawDecl(override val span: SourceSpan, val claim: Expr) : Decl()

/** `invariant p` in the body of a class, struct or record: p holds after construction and after every `pub` method. */
data class InvariantDecl(override val span: SourceSpan, val condition: Expr) : Decl()

/** `requires p` in the body of a class, struct or record: what its constructor needs of its arguments. */
data class RequiresDecl(override val span: SourceSpan, val condition: Expr) : Decl()

data class SetterBlock(
    override val span: SourceSpan, val paramName: String, val body: List<Stmt>,
    val requires: List<Contract> = emptyList(), val ensures: List<Contract> = emptyList(),
) : Node()

data class ComputedPropertyDecl(
    override val span: SourceSpan,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val returnType: TypeNode,
    val getter: List<Stmt>,
    val setter: SetterBlock?,
    /** The clauses of the getter. */
    val requires: List<Contract> = emptyList(),
    val ensures: List<Contract> = emptyList(),
    val examples: List<Example> = emptyList(),
) : Decl()

data class SubscriptDecl(
    override val span: SourceSpan,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val params: List<Param>,
    val returnType: TypeNode?,
    val isSetter: Boolean,
    val setterValueParam: Param?,
    val body: List<Stmt>,
    val requires: List<Contract> = emptyList(),
    val ensures: List<Contract> = emptyList(),
    val examples: List<Example> = emptyList(),
) : Decl()

data class ClassDecl(
    override val span: SourceSpan,
    val docComment: String?,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val typeParams: List<TypeParam>,
    val constructorParams: List<ConstructorParam>,
    val superTypes: List<TypeNode>,
    val whereClause: List<WhereConstraint>,
    val members: List<Decl>,
    val delegations: List<Pair<TypeNode, Expr>> = emptyList(),
) : Decl()

data class StructDecl(
    override val span: SourceSpan,
    val docComment: String?,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val typeParams: List<TypeParam>,
    val constructorParams: List<ConstructorParam>,
    val superTypes: List<TypeNode>,
    val whereClause: List<WhereConstraint>,
    val members: List<Decl>,
) : Decl()

data class RecordDecl(
    override val span: SourceSpan,
    val docComment: String?,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val typeParams: List<TypeParam>,
    val constructorParams: List<ConstructorParam>,
    val superTypes: List<TypeNode>,
    val whereClause: List<WhereConstraint>,
    val members: List<Decl>,
) : Decl()

data class InterfaceDecl(
    override val span: SourceSpan,
    val docComment: String?,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val typeParams: List<TypeParam>,
    val superTypes: List<TypeNode>,
    val whereClause: List<WhereConstraint>,
    val members: List<Decl>,
) : Decl()

data class SealedVariant(override val span: SourceSpan, val name: String, val params: List<ConstructorParam>) : Node()

data class SealedClassDecl(
    override val span: SourceSpan,
    val docComment: String?,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val typeParams: List<TypeParam>,
    val superTypes: List<TypeNode>,
    val variants: List<SealedVariant>,
) : Decl()

data class EnumCase(override val span: SourceSpan, val name: String, val rawValue: Expr?, val associatedParams: List<ConstructorParam>) : Node()

data class EnumDecl(
    override val span: SourceSpan,
    val docComment: String?,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val rawType: TypeNode?,
    val cases: List<EnumCase>,
) : Decl()

data class ExtendDecl(
    override val span: SourceSpan,
    val target: NamedTypeNode,
    val conformances: List<TypeNode>,
    val whereClause: List<WhereConstraint>,
    val members: List<Decl>,
    /** Written in the body of the sealed class above it, under its variants, and not as an `extend` of its own. */
    val inBody: Boolean = false,
) : Decl()

data class TypeAliasDecl(
    override val span: SourceSpan,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val name: String,
    val typeParams: List<TypeParam>,
    val aliasedType: TypeNode,
) : Decl()

data class LetDecl(
    override val span: SourceSpan,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val isWeak: Boolean,
    val name: String,
    val typeAnnotation: TypeNode?,
    val initializer: Expr?,
) : Decl()

data class VarDecl(
    override val span: SourceSpan,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val isWeak: Boolean,
    val name: String,
    val typeAnnotation: TypeNode?,
    val initializer: Expr?,
) : Decl()

data class FieldDecl(
    override val span: SourceSpan,
    val annotations: List<Annotation>,
    val visibility: Visibility,
    val isWeak: Boolean,
    val isMutable: Boolean,
    val name: String,
    val typeAnnotation: TypeNode,
    val initializer: Expr?,
) : Decl()

data class AssocTypeDecl(override val span: SourceSpan, val name: String, val bound: TypeNode?) : Decl()
data class InitBlock(override val span: SourceSpan, val body: List<Stmt>) : Decl()

sealed class CCPredicate : Node()
data class CCPlatform(override val span: SourceSpan, val platform: String) : CCPredicate()
data class CCArch(override val span: SourceSpan, val arch: String) : CCPredicate()
data class CCDebug(override val span: SourceSpan) : CCPredicate()
data class CCRelease(override val span: SourceSpan) : CCPredicate()
data class CCFeature(override val span: SourceSpan, val feature: String) : CCPredicate()

data class ConditionalCompilationBlock(
    override val span: SourceSpan,
    val predicate: CCPredicate,
    val thenDecls: List<Decl>,
    val elseDecls: List<Decl>,
) : Decl()

// ─── Types ────────────────────────────────────────────────────────────────

sealed class TypeNode : Node()

data class NullableTypeNode(override val span: SourceSpan, val inner: TypeNode, val depth: Int) : TypeNode()

data class NamedTypeNode(
    override val span: SourceSpan,
    val name: QualifiedName,
    val typeArgs: List<TypeNode>,
) : TypeNode()

data class ArrayTypeNode(override val span: SourceSpan, val element: TypeNode) : TypeNode()
data class MatrixTypeNode(override val span: SourceSpan, val element: TypeNode) : TypeNode()
data class MapTypeNode(override val span: SourceSpan, val key: TypeNode, val value: TypeNode) : TypeNode()

data class TupleTypeField(val name: String?, val type: TypeNode)
data class TupleTypeNode(override val span: SourceSpan, val fields: List<TupleTypeField>) : TypeNode()

data class FnTypeNode(override val span: SourceSpan, val paramTypes: List<TypeNode>, val returnType: TypeNode) : TypeNode()
data class PtrTypeNode(override val span: SourceSpan, val inner: TypeNode) : TypeNode()

// ─── Expressions ─────────────────────────────────────────────────────────

sealed class Expr : Node()

// Literals
data class IntLitExpr(override val span: SourceSpan, val text: String) : Expr()
data class FloatLitExpr(override val span: SourceSpan, val text: String) : Expr()
data class BoolLitExpr(override val span: SourceSpan, val value: Boolean) : Expr()
data class NilExpr(override val span: SourceSpan) : Expr()
data class CharLitExpr(override val span: SourceSpan, val text: String) : Expr()
data class RawStringExpr(override val span: SourceSpan, val text: String) : Expr()
data class ConstPiExpr(override val span: SourceSpan) : Expr()
data class ConstInfExpr(override val span: SourceSpan) : Expr()
data class ConstEExpr(override val span: SourceSpan) : Expr()

// Interpolated string
sealed class StringPart : Node()
data class StringTextPart(override val span: SourceSpan, val text: String) : StringPart()
data class StringInterpolationPart(override val span: SourceSpan, val expr: Expr, val formatSpec: String?) : StringPart()
data class InterpolatedStringExpr(override val span: SourceSpan, val parts: List<StringPart>) : Expr()

// Name/reference
data class IdentExpr(override val span: SourceSpan, val name: String) : Expr()
data class WildcardExpr(override val span: SourceSpan) : Expr()
data class ParenExpr(override val span: SourceSpan, val inner: Expr) : Expr()
/** Leaving instead of giving a value, on the right of `??`: `x ?? → nil`, `?? return`, `?? break`, `?? continue`, `?? throw e`. */
data class JumpExpr(override val span: SourceSpan, val stmt: Stmt) : Expr()
/** `e → …` on the right of `??`: what stands in place of the value of a Result, with its error by the name [name]. */
data class NamedErrorExpr(override val span: SourceSpan, val name: String, val nameSpan: SourceSpan, val body: Expr) : Expr()

// Lambda
data class LambdaParam(val name: String, val type: TypeNode?, val span: SourceSpan)
data class CaptureItem(val isCopy: Boolean, val name: String, val span: SourceSpan)
sealed class LambdaBody : Node()
data class ExprLambdaBody(override val span: SourceSpan, val expr: Expr) : LambdaBody()
data class BlockLambdaBody(override val span: SourceSpan, val stmts: List<Stmt>) : LambdaBody()
data class LambdaExpr(override val span: SourceSpan, val captureList: List<CaptureItem>, val params: List<LambdaParam>, val body: LambdaBody) : Expr()

// Binary/unary operators
enum class BinaryOp {
    PLUS, MINUS, STAR, SLASH, INT_DIV, MOD, POWER,
    BIT_AND, BIT_OR, BIT_XOR, LSHIFT, RSHIFT,
    AND, OR,
    /** `p ⇒ q`: false only when p holds and q does not; q is not evaluated when p is false. */
    IMPLIES,
    EQ, NEQ, LT, GT, LEQ, GEQ,
    /** `x ∈ xs` and `x ∉ xs` as conditions. */
    ELEM_OF, NOT_ELEM_OF,
    PIPELINE,
    /** `a ?▷ f(_)`: nil if `a` is nil, else `f` of the value in it. */
    NIL_PIPELINE,
    NULL_COALESCE,
}

enum class UnaryOp { NEGATE, NOT, BIT_NOT }

data class BinaryExpr(override val span: SourceSpan, val op: BinaryOp, val left: Expr, val right: Expr) : Expr()
data class UnaryExpr(override val span: SourceSpan, val op: UnaryOp, val operand: Expr) : Expr()
/**
 * `a ≤ b < c`, as it is written on paper: each comparison holds, and each operand is evaluated once and only
 * if those before it held. [ops] has one fewer than [operands].
 */
data class ChainedCompareExpr(override val span: SourceSpan, val operands: List<Expr>, val ops: List<BinaryOp>) : Expr() {
    /** The same claim with `∧`, each inner operand written twice: for a reader that has no effects to mind. */
    fun plain(): Expr = ops.indices.map { i -> BinaryExpr(span, ops[i], operands[i], operands[i + 1]) as Expr }.reduce { a, b -> BinaryExpr(span, BinaryOp.AND, a, b) }
}

// Postfix
data class MemberAccessExpr(override val span: SourceSpan, val receiver: Expr, val member: String) : Expr()
data class SafeNavExpr(override val span: SourceSpan, val receiver: Expr, val member: String) : Expr()
data class CallArg(val name: String?, val expr: Expr, val span: SourceSpan)
data class CallExpr(override val span: SourceSpan, val callee: Expr, val args: List<CallArg>, val trailingLambda: LambdaExpr?, val typeArgs: List<TypeNode> = emptyList()) : Expr()
data class IndexArg(val isStar: Boolean, val expr: Expr?, val span: SourceSpan)
data class IndexExpr(override val span: SourceSpan, val receiver: Expr, val indices: List<IndexArg>) : Expr()
data class ResultPropagateExpr(override val span: SourceSpan, val operand: Expr) : Expr()
data class ForceUnwrapExpr(override val span: SourceSpan, val operand: Expr) : Expr()
data class TypeTestExpr(override val span: SourceSpan, val operand: Expr, val type: TypeNode) : Expr()
data class SafeCastExpr(override val span: SourceSpan, val operand: Expr, val type: TypeNode) : Expr()
data class ForceCastExpr(override val span: SourceSpan, val operand: Expr, val type: TypeNode) : Expr()

// Control
data class InlineElseIfClause(val condition: Expr, val thenExpr: Expr, val span: SourceSpan)
data class InlineIfExpr(
    override val span: SourceSpan,
    val condition: Expr,
    val thenExpr: Expr,
    val elseIfClauses: List<InlineElseIfClause>,
    val elseExpr: Expr,
) : Expr()

// Collections
/**
 * `[a, b, c]`. With [these] it was written in braces after `∈` or `in`: `x ∈ {a, b}`, exactly those values,
 * which two elements in square brackets there are not (they are the interval from the first to the last).
 */
data class ArrayLiteralExpr(override val span: SourceSpan, val elements: List<Expr>, val these: Boolean = false) : Expr()
data class MapEntry(val key: Expr, val value: Expr, val span: SourceSpan)
data class MapLiteralExpr(override val span: SourceSpan, val entries: List<MapEntry>) : Expr()
data class EmptyMapExpr(override val span: SourceSpan) : Expr()
data class TupleLiteralExpr(override val span: SourceSpan, val elements: List<Expr>) : Expr()

/** `[a, b]`, `]a, b]` (open on the left), `]a, b[` and `[a, b[` (open on the right). */
enum class RangeKind { CLOSED, HALF_OPEN_LEFT, OPEN, HALF_OPEN_RIGHT }
data class RangeExpr(override val span: SourceSpan, val kind: RangeKind, val start: Expr, val end: Expr) : Expr()

// Comprehension
/** One `for x in xs` of a comprehension; [guard] is an `if` that stands before the next `for`. */
data class ComprehensionGenerator(val binding: Binding, val iterable: Expr, val span: SourceSpan, val guard: Expr? = null)
/** `[body for … if guard]`, which builds an array, or with a [key], `[key: body for …]`, a map. */
data class ListComprehensionExpr(
    override val span: SourceSpan,
    val body: Expr,
    val generators: List<ComprehensionGenerator>,
    val guard: Expr?,
    val key: Expr? = null,
) : Expr()

// Quantifiers
enum class QuantifierOp { FORALL, EXISTS, SUM, PRODUCT }
sealed class QuantifierBody : Node()
data class InlineQuantifierBody(override val span: SourceSpan, val expr: Expr) : QuantifierBody()
data class BlockQuantifierBody(override val span: SourceSpan, val stmts: List<Stmt>) : QuantifierBody()
data class BareIterableBody(override val span: SourceSpan, val iterable: Expr) : QuantifierBody()
data class QuantifierExpr(
    override val span: SourceSpan,
    val op: QuantifierOp,
    val binding: Binding?,
    val iterable: Expr?,
    val body: QuantifierBody,
    /** `∑ x ∈ xs if p(x): f(x)`: only the elements the condition holds for count. */
    val guard: Expr? = null,
) : Expr() {
    /**
     * A claim with its filter written into what is claimed: `∀ x ∈ xs if p: q` is `∀ x ∈ xs: p ⇒ q`, and
     * `∃ x ∈ xs if p: q` is `∃ x ∈ xs: p ∧ q`. A sum or a product keeps its filter, since what a term
     * that is left out counts as depends on its type.
     */
    fun plain(): QuantifierExpr {
        val claimed = (body as? InlineQuantifierBody)?.expr
        if (guard == null || claimed == null || op == QuantifierOp.SUM || op == QuantifierOp.PRODUCT) return this
        val joined = BinaryExpr(span, if (op == QuantifierOp.FORALL) BinaryOp.IMPLIES else BinaryOp.AND, ParenExpr(guard.span, guard), ParenExpr(claimed.span, claimed))
        return copy(guard = null, body = InlineQuantifierBody(body.span, joined))
    }
}

// Match
sealed class MatchArmBody : Node()
data class ExprMatchArmBody(override val span: SourceSpan, val expr: Expr) : MatchArmBody()
data class BlockMatchArmBody(override val span: SourceSpan, val stmts: List<Stmt>) : MatchArmBody()
data class MatchArm(override val span: SourceSpan, val pattern: Pattern, val guard: Expr?, val body: MatchArmBody) : Node()
data class MatchExpr(override val span: SourceSpan, val subject: Expr, val arms: List<MatchArm>) : Expr()

// ─── Statements ───────────────────────────────────────────────────────────

sealed class Stmt : Node()

data class LetStmt(
    override val span: SourceSpan,
    val isWeak: Boolean,
    val binding: Binding,
    val typeAnnotation: TypeNode?,
    val initializer: Expr?,
) : Stmt()

data class VarStmt(
    override val span: SourceSpan,
    val isWeak: Boolean,
    val binding: Binding,
    val typeAnnotation: TypeNode?,
    val initializer: Expr?,
) : Stmt()

data class ReturnStmt(override val span: SourceSpan, val value: Expr?) : Stmt()

data class IfLetBinding(val name: String, val typeAnnotation: TypeNode?, val span: SourceSpan)
data class ElseIfClause(val letBinding: IfLetBinding?, val condition: Expr, val body: List<Stmt>, val span: SourceSpan)

data class IfStmt(
    override val span: SourceSpan,
    val letBinding: IfLetBinding?,
    val condition: Expr,
    val thenBody: List<Stmt>,
    val elseIfClauses: List<ElseIfClause>,
    val elseBody: List<Stmt>?,
) : Stmt()

data class GuardLetStmt(
    override val span: SourceSpan,
    val name: String,
    val typeAnnotation: TypeNode?,
    val value: Expr,
    val elseBody: List<Stmt>,
) : Stmt()

data class ForStmt(
    override val span: SourceSpan,
    val label: String?,
    val binding: Binding,
    val iterable: Expr,
    val body: List<Stmt>,
    /** `invariant` lines that open the body: they hold before each iteration and after the last. */
    val invariants: List<Contract> = emptyList(),
    /** `for x in xs if cond`: the body runs for the elements the condition holds for. */
    val guard: Expr? = null,
) : Stmt() {
    /** The same loop with its filter written as an `if` around the body. */
    fun plain(): ForStmt = if (guard == null) this else copy(guard = null, body = listOf(IfStmt(guard.span, null, guard, body, emptyList(), null)))
}

data class WhileStmt(
    override val span: SourceSpan,
    val label: String?,
    val condition: Expr,
    val body: List<Stmt>,
    /** `invariant` lines that open the body: they hold whenever the condition is tested. */
    val invariants: List<Contract> = emptyList(),
    /** `decreases e`: an int that is smaller at each test of the condition and not negative when the body runs. */
    val decreases: Contract? = null,
) : Stmt()

/** `assert p`: p holds here. Checked while the program runs, left out of a release build. */
data class AssertStmt(override val span: SourceSpan, val condition: Expr) : Stmt()

data class MatchStmt(override val span: SourceSpan, val expr: MatchExpr) : Stmt()

sealed class DeferBody : Node()
data class SingleStmtDefer(override val span: SourceSpan, val stmt: Stmt) : DeferBody()
data class BlockDefer(override val span: SourceSpan, val stmts: List<Stmt>) : DeferBody()
data class DeferStmt(override val span: SourceSpan, val body: DeferBody) : Stmt()

data class ThrowStmt(override val span: SourceSpan, val expr: Expr) : Stmt()

/** `spawn` followed by an indented block, as a statement: the task's result is not kept. */
data class SpawnBlockStmt(override val span: SourceSpan, val captureList: List<CaptureItem>, val body: List<Stmt>) : Stmt()

/** `spawn f(x)` as a statement. */
data class SpawnStmt(override val span: SourceSpan, val expr: Expr) : Stmt()

/** `parallel` block: runs its statements in the enclosing scope and waits for every task spawned inside. */
data class ParallelStmt(override val span: SourceSpan, val body: List<Stmt>) : Stmt()

data class SpawnExpr(override val span: SourceSpan, val expr: Expr) : Expr()
/**
 * `xs par` after the collection of a for loop, comprehension or quantifier: iterate on all cores.
 * With [gpu] the word was `gpu`: the body is a kernel for the graphics processor.
 */
data class ParExpr(override val span: SourceSpan, val iterable: Expr, val gpu: Boolean = false) : Expr()

// @builder DSL — TypeName.build NEWLINE INDENT field = value ... DEDENT
data class BuilderCallExpr(
    override val span: SourceSpan,
    val typeName: String,
    val assignments: List<Pair<String, Expr>>,
) : Expr()

enum class DurationUnit { MS, S, M, H }
data class DurationLit(val amount: Long, val unit: DurationUnit, val span: SourceSpan)

sealed class SelectArm : Node()
data class ReceiveSelectArm(override val span: SourceSpan, val binding: String?, val channel: Expr, val body: List<Stmt>) : SelectArm()
data class AfterSelectArm(override val span: SourceSpan, val duration: DurationLit, val body: List<Stmt>) : SelectArm()
data class DefaultSelectArm(override val span: SourceSpan, val body: List<Stmt>) : SelectArm()
data class SelectStmt(override val span: SourceSpan, val arms: List<SelectArm>) : Stmt()

data class BreakStmt(override val span: SourceSpan, val label: String?) : Stmt()
data class ContinueStmt(override val span: SourceSpan, val label: String?) : Stmt()
data class YieldStmt(override val span: SourceSpan, val expr: Expr) : Stmt()
data class UnsafeBlock(override val span: SourceSpan, val stmts: List<Stmt>) : Stmt()

// Inline assembly: @asm[arch] / @asm[arch, feature...]
// Skipped by codegen if arch doesn't match the compile target.
data class AsmStmt(
    override val span: SourceSpan,
    val arch: String,                // "x86_64", "arm64", etc.
    val features: List<String>,      // ISA extensions: "avx2", "neon", etc.
    val instructions: List<String>,  // raw asm instruction strings (joined with \n in IR)
    val clobbers: List<String>,      // clobbered registers/resources: "x0", "rbx", "memory", "cc"
) : Stmt()

// Raw byte embedding: @bytes[arch]
data class BytesStmt(
    override val span: SourceSpan,
    val arch: String,
    val bytes: List<Int>,           // 0x00-0xFF hex/dec byte values
) : Stmt()

// Inline C block: @c followed by indented raw C code lines
data class CBlockStmt(
    override val span: SourceSpan,
    val lines: List<String>,
) : Stmt()

// Inline C++ block: @cpp followed by indented raw C++ code lines
data class CppBlockStmt(
    override val span: SourceSpan,
    val lines: List<String>,
) : Stmt()

enum class AssignOp {
    ASSIGN,
    PLUS_ASSIGN, MINUS_ASSIGN, STAR_ASSIGN, SLASH_ASSIGN, INT_DIV_ASSIGN, MOD_ASSIGN,
    AMP_ASSIGN, PIPE_ASSIGN, XOR_ASSIGN, LSHIFT_ASSIGN, RSHIFT_ASSIGN,
}

data class AssignStmt(override val span: SourceSpan, val target: Expr, val op: AssignOp, val value: Expr) : Stmt()
data class ExprStmt(override val span: SourceSpan, val expr: Expr) : Stmt()

// ─── Patterns ────────────────────────────────────────────────────────────

sealed class Pattern : Node()

data class OrPattern(override val span: SourceSpan, val alternatives: List<Pattern>) : Pattern()
data class LiteralPattern(override val span: SourceSpan, val expr: Expr) : Pattern()
data class RangePattern(override val span: SourceSpan, val range: RangeExpr) : Pattern()
data class NilPattern(override val span: SourceSpan) : Pattern()
data class WildcardPattern(override val span: SourceSpan) : Pattern()
data class BindingPattern(override val span: SourceSpan, val name: String) : Pattern()

sealed class TypePatternArgs : Node()
data class PositionalTypePatternArgs(override val span: SourceSpan, val patterns: List<Pattern>) : TypePatternArgs()
data class NamedTypePatternArgs(override val span: SourceSpan, val fields: List<PatternField>) : TypePatternArgs()
data class NoTypePatternArgs(override val span: SourceSpan) : TypePatternArgs()

data class PatternField(val name: String, val pattern: Pattern, val span: SourceSpan)
data class TypePattern(override val span: SourceSpan, val typeName: QualifiedName, val args: TypePatternArgs) : Pattern()
data class TuplePattern(override val span: SourceSpan, val elements: List<Pattern>) : Pattern()
