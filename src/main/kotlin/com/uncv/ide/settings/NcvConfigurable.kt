package com.uncv.ide.settings

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel

class NcvConfigurable : BoundConfigurable("Unreal Net Context Visualizer") {
    private val settings = NcvSettings.get()

    override fun createPanel(): DialogPanel {
        val s = settings.state
        return panel {
            row {
                checkBox("Show network execution context in C++ editors").bindSelected(s::enabled)
            }
            group("Execution Context") {
                row { checkBox("Server (blue)").bindSelected(s::showServer) }
                row { checkBox("Client (green)").bindSelected(s::showClient) }
                row {
                    checkBox("Both (purple)").bindSelected(s::showBoth)
                        .comment("Hidden by default: Both can cover large ranges (e.g. whole multicast functions).")
                }
                row { checkBox("Unknown (gray)").bindSelected(s::showUnknown) }
            }
            group("Conditional Display") {
                row {
                    checkBox("Authority / Non-Authority conditions").bindSelected(s::showAuthorityConditional)
                        .comment(
                            "Ranges whose context comes from HasAuthority(), role checks or GAS activation authority. " +
                                "This is an extra filter on top of the context filters above: such a range is shown only " +
                                "if both its context (Server/Client/…) and this option are enabled. Net-mode checks and " +
                                "RPC/RepNotify rules are not affected."
                        )
                }
            }
            group("Confidence") {
                row {
                    checkBox("High (solid)").bindSelected(s::showHighConfidence)
                    checkBox("Medium (dashed)").bindSelected(s::showMediumConfidence)
                    checkBox("Low (outline)").bindSelected(s::showLowConfidence)
                }
                row {
                    comment("Filters only change what is drawn. Hidden ranges stay blank; neighbouring markers are not merged over them and nothing is reclassified.")
                }
            }
            group("Appearance") {
                row("Position:") {
                    comboBox(StripPosition.entries.toList(), SimpleListCellRenderer.create("") { it.label })
                        .bindItem({ s.position }, { s.position = it ?: StripPosition.GUTTER_ICONS })
                }
                row("Bar width (px):") {
                    spinner(2..12).bindIntValue(s::stripWidth)
                }
                row {
                    comment(
                        "In the gutter-icon position the bar is drawn as a right-aligned gutter icon (3–5 px), so the IDE " +
                            "lays it out next to breakpoints and other icons without overlap. The folding column stays " +
                            "between it and the VCS change markers."
                    )
                }
            }
            group("Analysis") {
                row {
                    checkBox("Index headers of the enclosing Unreal project (Source/ and Plugins/) to resolve RPC declarations")
                        .bindSelected(s::indexProjectHeaders)
                }
                row {
                    checkBox("Infer function contexts from their call sites (call graph)").bindSelected(s::callGraphEnabled)
                }
                row("Maximum call depth:") {
                    spinner(1..5).bindIntValue(s::callGraphMaxDepth)
                        .comment("How many call levels away from a function with a known context are followed.")
                }
            }
            group("Blueprint GAS Policies") {
                row {
                    checkBox("Use NetExecutionPolicy values extracted from Blueprint abilities").bindSelected(s::useBlueprintPolicies)
                        .comment(
                            "Run Tools > Unreal Net Context > Extract Blueprint GAS Policies. It starts UnrealEditor-Cmd with a read-only " +
                                "Python script that reads the class default objects of Blueprint UGameplayAbility subclasses. The result is " +
                                "stored in the IDE system directory, not in the project. These are editor default values, not runtime observations."
                        )
                }
                row("Unreal Engine directory:") {
                    textField().bindText({ s.unrealEngineDir ?: "" }, { s.unrealEngineDir = it.trim() }).columns(40)
                        .comment("Empty: found from the .uproject EngineAssociation (Epic Games Launcher install or registered source build).")
                }
                row {
                    checkBox("Re-extract automatically when extracted Blueprints change").bindSelected(s::autoRefreshBlueprintPolicies)
                        .comment("Off by default: each run starts an Unreal Editor process. Outdated data is always marked and lowers the confidence.")
                }
            }
        }
    }

    override fun apply() {
        super.apply()
        settings.fireChanged()
    }
}
