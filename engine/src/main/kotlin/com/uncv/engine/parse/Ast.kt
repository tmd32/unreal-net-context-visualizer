package com.uncv.engine.parse

/** Expression tree for `if` conditions and simple initializers. Offsets are document offsets. */
sealed class Expr {
    abstract val start: Int
    abstract val end: Int
}

/** Possibly qualified identifier, e.g. `ENetRole::ROLE_Authority` -> parts [ENetRole, ROLE_Authority]. */
class NameExpr(val parts: List<String>, override val start: Int, override val end: Int) : Expr() {
    val last get() = parts.last()
}
class MemberExpr(val receiver: Expr, val name: String, override val start: Int, override val end: Int) : Expr()
class CallExpr(val callee: Expr, val args: List<Expr>, override val start: Int, override val end: Int) : Expr() {
    /** Simple name of the called function (`HasAuthority` for `GetOwner()->HasAuthority()`). */
    val name: String?
        get() = when (callee) {
            is NameExpr -> callee.last
            is MemberExpr -> callee.name
            else -> null
        }
    /** Qualifier parts for static calls, e.g. [UKismetSystemLibrary] for `UKismetSystemLibrary::IsServer(this)`. */
    val qualifier: List<String>
        get() = if (callee is NameExpr) callee.parts.dropLast(1) else emptyList()
}
class NotExpr(val operand: Expr, override val start: Int, override val end: Int) : Expr()
class BinaryExpr(val op: String, val left: Expr, val right: Expr, override val start: Int, override val end: Int) : Expr()
class LiteralExpr(val text: String, override val start: Int, override val end: Int) : Expr()
/** Anything the expression parser does not model (ternaries, assignments, arithmetic operands...). */
class OpaqueExpr(override val start: Int, override val end: Int) : Expr()

/** Statements inside function bodies. Offsets: [start] = first token start, [end] = last token end. */
sealed class Stmt {
    abstract val start: Int
    abstract val end: Int
}

class BlockStmt(
    override val start: Int,
    override val end: Int,
    val stmts: List<Stmt>,
    /** Offset just after `{` and just before `}`. */
    val innerStart: Int,
    val innerEnd: Int,
) : Stmt()

class IfStmt(
    override val start: Int,
    override val end: Int,
    val cond: Expr?,
    val condStart: Int,
    val condEnd: Int,
    val thenStmt: Stmt,
    val elseStmt: Stmt?,
    val isConstexpr: Boolean,
    /** Calls inside the condition (evaluated in the enclosing context). */
    val condCalls: CallsInRange = CallsInRange.EMPTY,
) : Stmt()

enum class JumpKind { RETURN, THROW, BREAK, CONTINUE, GOTO }
class JumpStmt(
    override val start: Int,
    override val end: Int,
    val kind: JumpKind,
    val lambdas: List<LambdaDef> = emptyList(),
    val calls: CallsInRange = CallsInRange.EMPTY,
) : Stmt()

/** for / while / do / switch / try: the body runs in the enclosing context; jumps inside do not exit the outer sequence. */
class CompoundStmt(
    override val start: Int,
    override val end: Int,
    val keyword: String,
    val bodies: List<Stmt>,
    /** Calls in the loop/switch header (evaluated in the enclosing context). */
    val headerCalls: CallsInRange = CallsInRange.EMPTY,
) : Stmt()

/** How a call names its target. */
enum class ReceiverKind {
    /** `Foo()` — member of the current class (or a base) or a free function. */
    IMPLICIT,
    /** `this->Foo()` */
    THIS,
    /** `Super::Foo()` */
    SUPER,
    /** `AClass::Foo()` / `Ns::Foo()` */
    QUALIFIED,
    /** `Obj->Foo()` / `Obj.Foo()` — receiver type unknown without type information. */
    OTHER,
}

class CallSiteSyntax(
    val name: String,
    val qualifier: List<String>,
    val receiver: ReceiverKind,
    val argCount: Int,
    val offset: Int,
    /** Class named by an `X::StaticClass()` argument (e.g. `TryActivateAbilityByClass(UFire::StaticClass())`). */
    val staticClassArg: String? = null,
    /**
     * Member-access chain before the call, nearest last: `Task->EventReceived.AddDynamic(...)` -> [Task, EventReceived],
     * `this->OnHit.Broadcast()` -> [this, OnHit]. A call in the chain is written `Name()`; anything else ends the chain.
     */
    val receiverChain: List<String> = emptyList(),
    /** Document offsets of the argument list (after `(` / at `)`). */
    val argsStart: Int = -1,
    val argsEnd: Int = -1,
    /** Per argument: the identifier when the argument is a single identifier (or `this`), else null. */
    val simpleArgs: List<String?> = emptyList(),
)

/**
 * A local variable declared or assigned in a statement, with what its type can be read from:
 * `UAbilityTask_X* Task = UAbilityTask_X::Make(...)`, `auto* Enemy = Cast<AEnemy>(Other)`, `MyTask = UAbilityTask_X::Make(...)`.
 */
class LocalVarSyntax(
    val name: String,
    /** Declared type (core class name, pointers / TObjectPtr stripped); null for `auto` or a plain assignment. */
    val declaredType: String?,
    /** `Q::Fn(` initializer: qualifier and function name. */
    val initQualifier: String?,
    val initCall: String?,
    /** `Cast<T>(` / `CastChecked<T>(` / `NewObject<T>(` initializer: T. */
    val initTemplateType: String?,
    val isDeclaration: Boolean,
)

/** A member variable of a class: `UPROPERTY(BlueprintAssignable) FOnDied OnDied;`, `TObjectPtr<UHealth> Health;`. */
class MemberVarDecl(
    val className: String,
    val name: String,
    /** Core type name (pointers / TObjectPtr / TWeakObjectPtr stripped). */
    val type: String,
    /** Specifiers of a preceding UPROPERTY(...), or null. */
    val upropertySpecifiers: List<String>?,
    val offset: Int,
)

/** `[this->]Target = Qualified::Value;` */
class SimpleAssignment(val target: String, val valueParts: List<String>, val offset: Int)

enum class FunctionRefKind {
    /** `&AMyActor::OnHit` (delegate binding, timer, function pointer). */
    ADDRESS_OF,
    /** `GET_FUNCTION_NAME_CHECKED(AMyActor, OnHit)` */
    NAME_MACRO,
    /** `BindUFunction(this, TEXT("OnHit"))` */
    NAME_STRING,
}

class FunctionRefSyntax(val qualifier: String?, val name: String, val kind: FunctionRefKind, val offset: Int)

/** Calls and function references found in a token range. */
class CallsInRange(val calls: List<CallSiteSyntax>, val refs: List<FunctionRefSyntax>) {
    companion object {
        val EMPTY = CallsInRange(emptyList(), emptyList())
    }
}

/** A member function declaration in a class body (from headers or inline definitions). */
class MethodDecl(
    val className: String,
    val name: String,
    val isVirtual: Boolean,
    val isOverride: Boolean,
    val isStatic: Boolean,
    /** Parameters without default arguments. */
    val minParams: Int,
    val maxParams: Int,
    /** Specifiers of a preceding UFUNCTION(...), or null when not a UFUNCTION. */
    val ufunctionSpecifiers: List<String>?,
    val offset: Int,
)

/** `case X:`, `default:` or a goto label. Control can enter here without passing preceding guards. */
class LabelStmt(override val start: Int, override val end: Int) : Stmt()

/** A simple local declaration `const bool bIsServer = HasAuthority();` (only const-qualified declarations are recorded). */
class LocalConstDecl(val name: String, val init: Expr)

/** Expression / declaration statement. May contain lambda bodies. */
class SimpleStmt(
    override val start: Int,
    override val end: Int,
    val lambdas: List<LambdaDef>,
    val constDecl: LocalConstDecl?,
    val calls: CallsInRange = CallsInRange.EMPTY,
    val assignment: SimpleAssignment? = null,
    val localVar: LocalVarSyntax? = null,
) : Stmt()

class LambdaDef(val start: Int, val body: BlockStmt)

class FunctionDef(
    /** Qualified name segments, e.g. [AMyActor, ServerFire_Implementation]. */
    val nameSegments: List<String>,
    /** Class whose body lexically contains this definition (inline definitions in headers). */
    val enclosingClass: String?,
    val nameStart: Int,
    val nameEnd: Int,
    val declStart: Int,
    val body: BlockStmt,
    /** Number of parameters in the definition (`()` and `(void)` = 0). */
    val paramCount: Int = 0,
    /** `virtual` / `override` written on this definition (inline definitions in class bodies). */
    val isVirtual: Boolean = false,
    val isOverride: Boolean = false,
    /** Parameter name -> core type name (only parameters whose name and type could be read). */
    val paramTypes: Map<String, String> = emptyMap(),
) {
    val name get() = nameSegments.last()
    val ownerClass: String? get() = if (nameSegments.size >= 2) nameSegments[nameSegments.size - 2] else enclosingClass
    val qualifiedName get() = nameSegments.joinToString("::")
    val isConstructorOrDestructor get() = name.startsWith("~") || (ownerClass != null && name == ownerClass)
}

class ClassDecl(
    val name: String,
    val bases: List<String>,
    val reflectionMacro: String?,
    val nameOffset: Int,
    /** Identifiers inside UCLASS(...), e.g. [Abstract, Blueprintable]. */
    val reflectionSpecifiers: List<String> = emptyList(),
)

/** A `UFUNCTION(...)` declaration found in a class body. */
class UFunctionDecl(
    val className: String?,
    val functionName: String,
    /** Flag specifiers, e.g. [Server, Reliable, WithValidation]. */
    val specifiers: List<String>,
    /** Valued specifiers, e.g. {Server=ServerCustomImpl, Category=Net}. */
    val args: Map<String, String>,
    val offset: Int,
)

/** A `UPROPERTY(ReplicatedUsing = OnRep_X)` property. */
class RepNotifyDecl(
    val className: String?,
    val propertyName: String,
    val functionName: String,
    val offset: Int,
)

class ParsedFile(
    val functions: List<FunctionDef>,
    val classes: List<ClassDecl>,
    val ufunctions: List<UFunctionDecl>,
    val repNotifies: List<RepNotifyDecl>,
    val methods: List<MethodDecl> = emptyList(),
    val members: List<MemberVarDecl> = emptyList(),
    /** Delegate / event type names declared with DECLARE_*DELEGATE* / DECLARE_*EVENT* macros. */
    val delegateTypes: List<String> = emptyList(),
)
