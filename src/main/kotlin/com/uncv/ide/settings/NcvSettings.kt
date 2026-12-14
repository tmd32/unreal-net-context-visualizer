package com.uncv.ide.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.messages.Topic
import com.uncv.engine.model.Confidence
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.Region

enum class StripPosition(val label: String) {
    /** Right end of the gutter icon column, i.e. just left of the folding and VCS change-marker columns. */
    GUTTER_ICONS("Gutter: after gutter icons, next to the fold/VCS columns"),
    /** Left free-painters area of the gutter (right of line numbers, left of icons). */
    GUTTER("Gutter: right of line numbers"),
    RIGHT_EDGE("Text area: right edge of the editor"),
    RIGHT_MARGIN("Text area: at the right margin guide"),
}

/**
 * Global (application-level) settings, persisted in `unrealNetContextVisualizer.xml` under the IDE config directory.
 * Display filters only affect rendering; analysis results are never changed by them.
 */
class NcvState : BaseState() {
    var enabled by property(true)

    // Context filters
    var showServer by property(true)
    var showClient by property(true)
    /** Both can cover large ranges, so it is hidden by default. */
    var showBoth by property(false)
    /** Unknown regions are hidden by default. */
    var showUnknown by property(false)

    /** Regions whose classification depends on an Authority / role / GAS-activation condition. */
    var showAuthorityConditional by property(true)

    // Confidence filters
    var showHighConfidence by property(true)
    var showMediumConfidence by property(true)
    var showLowConfidence by property(true)

    var position by enum(StripPosition.GUTTER_ICONS)
    var stripWidth by property(4)
    /** Index headers of the enclosing .uproject (Source/ and Plugins/) to resolve RPC declarations. */
    var indexProjectHeaders by property(true)
    /** Propagate contexts through the call graph of the enclosing Unreal project. */
    var callGraphEnabled by property(true)
    /** Maximum call-chain length (from a function with known context) that is followed. */
    var callGraphMaxDepth by property(4)

    /** Use Blueprint GAS policies extracted in the Unreal Editor (when an extraction exists). */
    var useBlueprintPolicies by property(true)
    /** Engine root for the extraction (empty: from the .uproject EngineAssociation). */
    var unrealEngineDir by string("")
    /**
     * Re-run the extraction automatically when extracted Blueprints changed. Off by default: it starts an
     * UnrealEditor-Cmd process (tens of seconds, several GB of memory).
     */
    var autoRefreshBlueprintPolicies by property(false)
}

@Service(Service.Level.APP)
@State(name = "UnrealNetContextVisualizer", storages = [Storage("unrealNetContextVisualizer.xml")])
class NcvSettings : SimplePersistentStateComponent<NcvState>(NcvState()) {

    /**
     * Render-time filter. A region is drawn when its context, its confidence AND (if it depends on an authority
     * condition) the authority filter are all enabled. Hidden regions are left blank — they are not reclassified
     * and neighbouring regions are not extended over them.
     */
    fun isVisible(region: Region): Boolean =
        isVisible(region.context) && isVisible(region.confidence) &&
            (!region.authorityConditional || state.showAuthorityConditional)

    fun isVisible(context: NetContext): Boolean = when (context) {
        NetContext.SERVER -> state.showServer
        NetContext.CLIENT -> state.showClient
        NetContext.BOTH -> state.showBoth
        NetContext.UNKNOWN -> state.showUnknown
    }

    fun isVisible(confidence: Confidence): Boolean = when (confidence) {
        Confidence.HIGH -> state.showHighConfidence
        Confidence.MEDIUM -> state.showMediumConfidence
        Confidence.LOW -> state.showLowConfidence
    }

    fun fireChanged() {
        ApplicationManager.getApplication().messageBus.syncPublisher(NcvSettingsListener.TOPIC).settingsChanged()
    }

    companion object {
        fun get(): NcvSettings = service()
    }
}

fun interface NcvSettingsListener {
    fun settingsChanged()

    companion object {
        val TOPIC: Topic<NcvSettingsListener> = Topic.create("Unreal Net Context settings", NcvSettingsListener::class.java)
    }
}
