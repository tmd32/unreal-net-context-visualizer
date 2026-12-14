package com.uncv.ide.editor

import com.intellij.openapi.util.text.StringUtil
import com.uncv.engine.model.Evidence
import com.uncv.engine.model.EvidenceKind
import com.uncv.engine.model.Region
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** Navigation target encoded in detail-popup hyperlinks. [path] null = the file the popup belongs to. */
data class NavTarget(val path: String?, val line: Int)

object TooltipFormatter {
    private const val NAV_PREFIX = "uncv-nav:"

    /** Hover tooltip: context, confidence, the decisive condition, and the fact that this is static analysis. */
    fun compactHtml(region: Region): String {
        val color = NetColors.hex(NetColors.of(region.context))
        val sb = StringBuilder("<html><body>")
        sb.append("<b><span style='color:$color'>").append(esc(region.context.label)).append("</span></b>")
        sb.append(" &middot; Confidence: <b>").append(region.confidence.label).append("</b>")
        if (region.gasPolicy.isNotEmpty()) {
            sb.append(" &middot; Policy: <b>").append(esc(region.gasPolicy)).append("</b>")
            policyBadge(region)?.let { sb.append(' ').append(it) }
        }
        val key = region.keyCondition.ifEmpty { region.title.substringAfter(" — ", "") }
        if (key.isNotEmpty()) sb.append("<br>").append(code(key))
        sb.append("<br><small>Static analysis &middot; click the marker for details</small>")
        sb.append("</body></html>")
        return sb.toString()
    }

    /** Blueprint CDO data is shown in its own color so it is never mistaken for the C++ static analysis. */
    private const val BLUEPRINT_COLOR = "#C77C02"

    /** `[C++]` / `[C++ + BP]` / `[BP outdated]` next to the policy. */
    private fun policyBadge(region: Region): String? = when {
        region.policySource.isEmpty() -> null
        "outdated" in region.policySource -> "<font color='$BLUEPRINT_COLOR'>[C++ + BP, outdated]</font>"
        "Blueprint CDO" in region.policySource -> "<font color='$BLUEPRINT_COLOR'>[C++ + BP]</font>"
        else -> "[C++]"
    }

    private fun section(sb: StringBuilder, title: String, items: List<Evidence>, italic: Boolean = false, color: String? = null) {
        if (items.isEmpty()) return
        sb.append("<p><b>")
        if (color != null) sb.append("<font color='$color'>")
        sb.append(title)
        if (color != null) sb.append("</font>")
        sb.append("</b></p><ul>")
        for (e in items) {
            sb.append("<li>")
            if (italic) sb.append("<i>")
            if (color != null) sb.append("<font color='$color'>")
            sb.append(code(e.text))
            if (color != null) sb.append("</font>")
            if (italic) sb.append("</i>")
            location(e)?.let { sb.append(" <small>(").append(it).append(")</small>") }
            sb.append("</li>")
        }
        sb.append("</ul>")
    }

    /** Detail popup: everything, with navigation links for evidence that points at code. */
    fun detailHtml(region: Region, blueprintStatus: String? = null): String {
        val color = NetColors.hex(NetColors.of(region.context))
        val sb = StringBuilder("<html><body style='margin:6px'>")
        sb.append("<b><span style='color:$color'>").append(esc(region.context.label)).append("</span></b>")
        val key = region.keyCondition.ifEmpty { region.title.substringAfter(" — ", "") }
        if (key.isNotEmpty()) sb.append(" — ").append(code(key))
        sb.append("<p><b>Confidence: ").append(region.confidence.label).append("</b>")
        if (region.confidenceReason.isNotEmpty()) sb.append(" — ").append(code(region.confidenceReason))
        sb.append("<br><small>Source: static analysis of the code, not runtime observation.")
        if (region.authorityConditional) sb.append(" Depends on an Authority / role condition.")
        sb.append("</small></p>")

        val ev = region.evidence.distinctBy { it.kind to it.text }
        if (region.gasPolicy.isNotEmpty()) {
            section(sb, "NetExecutionPolicy: ${esc(region.gasPolicy)} — C++ static analysis", ev.filter { it.kind == EvidenceKind.GAS_POLICY })
            section(sb, "Blueprint classes — Unreal Editor CDO extraction (not runtime)", ev.filter { it.kind == EvidenceKind.BLUEPRINT }, color = BLUEPRINT_COLOR)
            sb.append("<p><small>Policy source: ").append(esc(region.policySource.ifEmpty { "C++ static" }))
            blueprintStatus?.let { sb.append("<br><font color='$BLUEPRINT_COLOR'>Blueprint data: ").append(esc(it)).append("</font>") }
            sb.append("</small></p>")
            sb.append("<p><b>ActivationMode / prediction path</b>: ")
                .append(esc(region.activationModes.ifEmpty { "not narrowed" }))
                .append("<br><small>ActivationMode belongs to the activated instance (Authority on the server; Predicting → Confirmed/Rejected on a ")
                .append("predicting client). PredictionKeys exist on both sides and are not used to decide the side.</small></p>")
        }
        section(sb, "Activation paths", ev.filter { it.kind == EvidenceKind.ACTIVATION })
        section(sb, "Callback paths (AbilityTask / delegate / timer)", ev.filter { it.kind == EvidenceKind.INDIRECT })
        section(sb, "Evidence", ev.filter { it.kind !in setOf(EvidenceKind.CAVEAT, EvidenceKind.GAS_POLICY, EvidenceKind.BLUEPRINT, EvidenceKind.ACTIVATION, EvidenceKind.INDIRECT, EvidenceKind.UNDETERMINED, EvidenceKind.CALL_SITE) })
        section(sb, "From the call graph", ev.filter { it.kind == EvidenceKind.CALL_SITE })
        section(sb, "Not determined", ev.filter { it.kind == EvidenceKind.UNDETERMINED }, italic = true)
        section(sb, "Limits", ev.filter { it.kind == EvidenceKind.CAVEAT }, italic = true)
        sb.append("<p><b>Possible worlds</b>: ").append(esc(region.worlds))
        if (region.typicalWorlds.isNotEmpty() && region.typicalWorlds != region.worlds) {
            sb.append("<br><b>Typical worlds</b>: ").append(esc(region.typicalWorlds))
        }
        sb.append("<br><small>World = process net mode × local role of the checked actor. Possible = every world the analysis cannot rule out; ")
        sb.append("typical = the intended / common case used for Medium-confidence results.</small></p>")
        sb.append("</body></html>")
        return sb.toString()
    }

    /** Clickable location text for an evidence item, or null. */
    private fun location(e: Evidence): String? {
        val parts = ArrayList<String>()
        val line = e.line
        val location = e.location
        val targetPath = e.targetPath
        val targetLine = e.targetLine
        if (line != null) parts += link(NavTarget(null, line), "line ${line + 1}")
        if (location != null) {
            parts += if (targetPath != null && targetLine != null) link(NavTarget(targetPath, targetLine), esc(location)) else esc(location)
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private fun link(target: NavTarget, label: String): String {
        val encoded = URLEncoder.encode(target.path ?: "", StandardCharsets.UTF_8)
        return "<a href='$NAV_PREFIX$encoded#${target.line}'>$label</a>"
    }

    fun parseNav(href: String?): NavTarget? {
        if (href == null || !href.startsWith(NAV_PREFIX)) return null
        val body = href.removePrefix(NAV_PREFIX)
        val hash = body.lastIndexOf('#')
        if (hash < 0) return null
        val path = URLDecoder.decode(body.substring(0, hash), StandardCharsets.UTF_8).ifEmpty { null }
        val line = body.substring(hash + 1).toIntOrNull() ?: return null
        return NavTarget(path, line)
    }

    private fun esc(s: String) = StringUtil.escapeXmlEntities(s)

    /** Escapes and renders `backtick` spans as code. */
    private fun code(s: String): String {
        val parts = esc(s).split('`')
        return parts.mapIndexed { i, p -> if (i % 2 == 1) "<code>$p</code>" else p }.joinToString("")
    }
}
