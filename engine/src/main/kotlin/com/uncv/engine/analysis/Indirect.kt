package com.uncv.engine.analysis

import com.uncv.engine.model.ExecSet

/** How a callback gets invoked. */
enum class BindingKind { DELEGATE, TIMER, ABILITY_TASK }

/**
 * A callback binding found in code: `Obj->OnHit.AddDynamic(this, &AFoo::OnHit)`, `SetTimer(H, this, &AFoo::Tick, 1.f)`,
 * `Task->EventReceived.AddDynamic(this, &UGA::OnEvent)`, or a lambda passed to one of those.
 *
 * The binding site only registers the callback; the context it runs in comes from the *invocation* site (broadcast /
 * execute, the SetTimer call, or the task's ReadyForActivation call) — never from the binding site.
 */
data class BindingFact(
    val kind: BindingKind,
    val api: String,
    /** Callback function as written (`&Qualifier::Name`, or a UFUNCTION name string); null for lambdas. */
    val targetQualifier: String?,
    val targetName: String?,
    /** Callback lambda node; null for functions. */
    val targetLambda: FnKey?,
    val enclosingOwner: String?,
    /** Delegate expression as written, e.g. `WaitEventTask->EventReceived`. */
    val delegateText: String,
    /** Delegate member name (or local delegate variable name). */
    val member: String?,
    /** Type of the object whose member [member] is (current class for `OnHit.AddDynamic`); null when unknown. */
    val ownerType: String?,
    /** Set when the delegate is a local variable of the binding function (bound here, executed or passed to SetTimer here). */
    val localDelegateVar: String?,
    /** ABILITY_TASK: task variable and its class. */
    val taskVar: String?,
    val taskClass: String?,
    /** Function containing the binding / SetTimer call and the conditions there. */
    val caller: FnKey,
    val condPossible: ExecSet,
    val condTypical: ExecSet,
    val conditionText: String?,
    val path: String?,
    val fileName: String,
    val line: Int,
)

/** `OnHit.Broadcast(...)`, `Delegate.ExecuteIfBound(...)`, `Delegate.Execute(...)`. */
data class BroadcastFact(
    val api: String,
    val member: String,
    val ownerType: String?,
    val localDelegateVar: String?,
    val caller: FnKey,
    val condPossible: ExecSet,
    val condTypical: ExecSet,
    val conditionText: String?,
    val path: String?,
    val fileName: String,
    val line: Int,
)

/** An AbilityTask delegate whose broadcast behaviour was verified in the UE 5.8 sources. */
class TaskDelegateSpec(val member: String, val broadcastAt: String, val condition: String)

class TaskSpec(val taskClass: String, val factories: Set<String>, val delegates: List<TaskDelegateSpec>, val notes: String)

/**
 * Verified UE 5.8 AbilityTask behaviour (Engine/Plugins/Runtime/GameplayAbilities/.../Tasks, GameplayTasks).
 *
 * Common facts (AbilityTask.cpp:197, GameplayTask.cpp:56):
 *  - A task is created by its static factory (NewAbilityTask) and does nothing until ReadyForActivation() calls
 *    Activate() — in the process (and ability instance) that called it.
 *  - Every delegate below is broadcast from callbacks of *that* task object, only while
 *    ShouldBroadcastAbilityTaskDelegates() is true (the owning ability instance is active).
 *  - None of these tasks is a simulated task (bSimulatedTask is false), so they are not replicated to other machines.
 * Therefore a callback bound to one of these delegates runs in the process where the task was activated. Whether the
 * event happens at all (montage ends, input arrives, target data is sent) is not analyzed.
 */
object AbilityTaskCatalog {
    private const val ACTIVE_ONLY = "Broadcast only while the owning ability is active (ShouldBroadcastAbilityTaskDelegates)."

    val TASKS: Map<String, TaskSpec> = listOf(
        TaskSpec(
            "UAbilityTask_WaitGameplayEvent", setOf("WaitGameplayEvent"),
            listOf(
                TaskDelegateSpec(
                    "EventReceived", "AbilityTask_WaitGameplayEvent.cpp:58",
                    "When the target ASC (the ability's ASC or OptionalExternalTarget) receives a matching gameplay event in this process " +
                        "(HandleGameplayEvent / SendGameplayEventToActor are local calls, not replicated). $ACTIVE_ONLY",
                ),
            ),
            "Events sent on another machine do not reach this task.",
        ),
        TaskSpec(
            "UAbilityTask_PlayMontageAndWait", setOf("CreatePlayMontageAndWaitProxy"),
            listOf(
                TaskDelegateSpec("OnCompleted", "AbilityTask_PlayMontageAndWait.cpp:91", "When the montage played by this task ends without interruption in this process. $ACTIVE_ONLY"),
                TaskDelegateSpec("OnBlendedIn", "AbilityTask_PlayMontageAndWait.cpp:63", "When the montage finishes blending in in this process. $ACTIVE_ONLY"),
                TaskDelegateSpec("OnBlendOut", "AbilityTask_PlayMontageAndWait.cpp:54", "When the montage starts blending out (not interrupted) in this process. $ACTIVE_ONLY"),
                TaskDelegateSpec("OnInterrupted", "AbilityTask_PlayMontageAndWait.cpp:45,75,98", "When the montage is interrupted or the ability is cancelled while it plays. $ACTIVE_ONLY"),
                TaskDelegateSpec("OnCancelled", "AbilityTask_PlayMontageAndWait.cpp:182,193", "When the montage could not be played (no AnimInstance / PlayMontage failed) or on ExternalCancel. $ACTIVE_ONLY"),
            ),
            "The montage is played through the ASC in this process; montage replication to simulated proxies does not run this task on them.",
        ),
        TaskSpec(
            "UAbilityTask_WaitTargetData", setOf("WaitTargetData", "WaitTargetDataUsingActor"),
            listOf(
                TaskDelegateSpec(
                    "ValidData", "AbilityTask_WaitTargetData.cpp:251,299",
                    "Locally controlled instance: when its target actor produces data. Server instance of a remote client: when the client's " +
                        "replicated target data arrives (or the server's own target actor produces it if ShouldProduceTargetDataOnServer). $ACTIVE_ONLY",
                ),
                TaskDelegateSpec("Cancelled", "AbilityTask_WaitTargetData.cpp:244,266,331,353", "When targeting is cancelled locally, by replicated cancellation, or rejected. Not always gated by ShouldBroadcastAbilityTaskDelegates (line 331)."),
            ),
            "The server-side callback depends on the client sending target data; that is not analyzed.",
        ),
        TaskSpec(
            "UAbilityTask_WaitDelay", setOf("WaitDelay"),
            listOf(TaskDelegateSpec("OnFinish", "AbilityTask_WaitDelay.cpp:47", "When the world timer set in Activate fires in this process. $ACTIVE_ONLY")),
            "Uses this world's FTimerManager.",
        ),
        TaskSpec(
            "UAbilityTask_WaitInputPress", setOf("WaitInputPress"),
            listOf(
                TaskDelegateSpec(
                    "OnPress", "AbilityTask_WaitInputPress.cpp:43",
                    "Locally controlled instance: on local input press (or immediately with bTestAlreadyPressed). Server instance of a remote " +
                        "client: when the client's InputPressed replicated event arrives. $ACTIVE_ONLY",
                ),
            ),
            "The server-side callback depends on the client reporting input; that is not analyzed.",
        ),
        TaskSpec(
            "UAbilityTask_WaitInputRelease", setOf("WaitInputRelease"),
            listOf(
                TaskDelegateSpec(
                    "OnRelease", "AbilityTask_WaitInputRelease.cpp:43",
                    "Locally controlled instance: on local input release. Server instance of a remote client: when the client's " +
                        "InputReleased replicated event arrives. $ACTIVE_ONLY",
                ),
            ),
            "The server-side callback depends on the client reporting input; that is not analyzed.",
        ),
    ).associateBy { it.taskClass }

    fun task(cls: String?): TaskSpec? = cls?.let { TASKS[it] }

    /** The task class created by `Q::Factory(...)` when it is a verified factory. */
    fun taskForFactory(qualifier: String?, factory: String?): String? =
        TASKS[qualifier]?.takeIf { factory in it.factories }?.taskClass
}

object DelegateApis {
    /** Binds a callback to the delegate it is called on: `Delegate.AddDynamic(Obj, &C::F)`. */
    val BIND = setOf(
        "AddDynamic", "AddUniqueDynamic", "BindDynamic", "AddUObject", "AddLambda", "AddWeakLambda", "AddSPLambda", "AddRaw",
        "AddSP", "AddUFunction", "AddStatic", "BindUObject", "BindLambda", "BindWeakLambda", "BindSPLambda", "BindRaw",
        "BindSP", "BindUFunction", "BindStatic", "BindThreadSafeSP",
    )
    /** Creates a delegate value: `FTimerDelegate::CreateUObject(this, &C::F)`. */
    val CREATE = setOf(
        "CreateUObject", "CreateLambda", "CreateWeakLambda", "CreateSPLambda", "CreateRaw", "CreateSP", "CreateUFunction",
        "CreateStatic", "CreateThreadSafeSP",
    )
    /** `Delegate.Add(FDelegate::CreateUObject(...))` */
    val ADD_VALUE = setOf("Add", "AddUnique")
    val INVOKE = setOf("Broadcast", "Execute", "ExecuteIfBound")
    val TIMER = setOf("SetTimer", "SetTimerForNextTick")
}
