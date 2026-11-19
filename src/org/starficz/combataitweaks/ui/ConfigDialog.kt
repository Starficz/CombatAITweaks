package org.starficz.combataitweaks.ui

import com.fs.starfarer.api.ui.CutStyle
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.ui.UIPanelAPI
import com.fs.starfarer.loading.specs.HullVariantSpec
import org.lwjgl.input.Keyboard
import org.starficz.combataitweaks.ReflectionUtils.invoke
import org.starficz.combataitweaks.CombatAIConfig
import org.starficz.starui.Alignment
import org.starficz.starui.Axis
import org.starficz.starui.Size
import org.starficz.starui.StarUIManager
import org.starficz.starui.TextAlign
import org.starficz.starui.UIState
import org.starficz.starui.components.AreaCheckbox
import org.starficz.starui.components.Box
import org.starficz.starui.components.Button
import org.starficz.starui.components.Column
import org.starficz.starui.components.Divider
import org.starficz.starui.components.FlexSpacer
import org.starficz.starui.components.Row
import org.starficz.starui.components.Text
import org.starficz.starui.components.TextField
import org.starficz.starui.modifier.Modifier
import org.starficz.starui.modifier.align
import org.starficz.starui.modifier.border
import org.starficz.starui.modifier.onAdvance
import org.starficz.starui.modifier.tooltip
import org.starficz.starui.vanilla.ButtonFont
import org.starficz.starui.vanilla.Font
import org.starficz.starui.vanilla.HoloBackground
import org.starficz.starui.window.DialogStatic
import org.starficz.starui.window.showDialog
import java.awt.Color
import kotlin.math.roundToInt

class ConfigDialog() {
    companion object {
        const val ENABLE_CAT_AI_TAG = "cat_custom_ai_enabled"
        private const val CONTENT_WIDTH = 580f
        private const val BUTTON_WIDTH = 150f
        private const val BUTTON_HEIGHT = 25f
    }

    fun show() {
        val refitTab = StarUIManager.currentCoreUITabPanel ?: return
        val refitPanel = refitTab.invoke("getRefitPanel") as UIPanelAPI
        val shipDisplay = refitPanel.invoke("getShipDisplay") as UIPanelAPI
        val baseVariant = shipDisplay.invoke("getCurrentVariant") as HullVariantSpec

        // 1. Extract config and initialize the State Tracker
        val existingTag = baseVariant.tags.find { it.startsWith(CombatAIConfig.TAG_PREFIX) }
        val currentConfig = if (existingTag != null) {
            CombatAIConfig.fromJsonString(existingTag.removePrefix(CombatAIConfig.TAG_PREFIX))
        } else {
            CombatAIConfig()
        }

        val editorState = ConfigUIState(currentConfig, baseVariant.hasTag(ENABLE_CAT_AI_TAG))

        fun save() {
            val newConfig = editorState.buildConfig()
            val tagsToDrop = baseVariant.tags.filter { it.startsWith(CombatAIConfig.TAG_PREFIX) || it == ENABLE_CAT_AI_TAG }
            tagsToDrop.forEach { baseVariant.tags.remove(it) }
            baseVariant.addTag(CombatAIConfig.TAG_PREFIX + newConfig.toJsonString())
            if (editorState.isEnabled.value || baseVariant.hullSpec.sourceMod?.id == "SCY")
                baseVariant.addTag(ENABLE_CAT_AI_TAG)
            if (baseVariant.hullSpec.isPhase)
                baseVariant.removeTag(ENABLE_CAT_AI_TAG)

            refitPanel.invoke("syncWithCurrentVariant")
        }

        // 2. Build UI: vanilla's dialog window (dim, modal, Escape cancels), opaque so the refit screen doesn't show
        // through, and without the burst of static (that belongs to the campaign's dialogs, not the refit screen).
        // Its own button row is off: Reset, Save and Cancel share one row at the bottom of the content.
        showDialog(
            size = Size.mixed(Axis.Exact(CONTENT_WIDTH), Axis.WrapContent),
            confirmText = null,
            cancelText = null,
            static = DialogStatic.None,
            onConfirm = { save() },
            background = HoloBackground.Dialog
        ) { dialog ->
            Column(
                size = Size.mixed(Axis.Exact(CONTENT_WIDTH), Axis.WrapContent),
                modifier = Modifier.onAdvance { editorState.sanitizeInputs() },
                horizontalAlignment = Alignment.CenterHorizontally,
                spacing = 10f
            ) {
                // --- HEADER ---
                Text("Combat AI Tweaks Configuration", font = Font.ORBITRON_24)
                Divider()

                // --- DESCRIPTIONS ---
                Column(spacing = 6f) {
                    val descColor = Color.LIGHT_GRAY
                    val descSize = Size.mixed(Axis.Exact(CONTENT_WIDTH), Axis.WrapContent)
                    Text("This AI uses predictive timelines to anticipate incoming damage and flux before it happens. It constantly simulates two futures: holding its ground, and retreating to a safe point.", descSize, color = descColor)
                    Text("Venting is determined by simulating the exact \"Vulnerability Window\" (Time to Vent + Shield Raise Time + Buffer) and calculating the exact armor/hull damage the ship will take during that window.", descSize, color = descColor)
                    Text("AI Behaviors (Advance, Backoff, Disengage) are driven by the ship's predicted future flux, not just its current flux. This allows the ship to aggressively dive if it knows the enemy cannot generate enough threat, or preemptively back off before taking lethal burst damage.", descSize, color = descColor)
                }

                if (baseVariant.hullSpec.sourceMod?.id == "SCY") {
                    Box(Size.exact(300f, 30f), Modifier.border()) {
                        Text("SCY Ships must use the Custom Combat AI", modifier = Modifier.align(Alignment.Center))
                    }
                } else if (baseVariant.hullSpec.isPhase) {
                    Box(Size.exact(320f, 30f), Modifier.border()) {
                        Text("Phase Ships cannot use the Custom Combat AI", modifier = Modifier.align(Alignment.Center))
                    }
                }
                else AreaCheckbox("Enable Custom Combat AI for this ship", bind = editorState.isEnabled, size = Size.exact(300f, 30f))

                // --- FORM VARIABLES ---
                fun UIPanelAPI.addRow(label: String, state: UIState<String>, suffix: String, tooltipText: String) {
                    Row(
                        modifier = Modifier.tooltip(tooltipText, width = 300f, location = TooltipMakerAPI.TooltipLocation.RIGHT),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(label, Size.mixed(Axis.Exact(270f), Axis.WrapContent))
                        TextField(state, Size.exact(45f, 25f), font = Font.INSIGNIA_15)
                        Text(suffix, Size.mixed(Axis.Exact(45f), Axis.WrapContent))
                    }
                }

                Column(spacing = 3f, horizontalAlignment = Alignment.CenterHorizontally) {
                    addRow("Vent Prediction Buffer", editorState.bufferTime, "s  ",
                        "Adds extra time to the vent vulnerability prediction. Higher values make the AI more cautious.")
                    addRow("Effective Shield Arc", editorState.safeShieldArc, "deg",
                        "Degrees of shield arc needed to catch immediate threats. A smaller arc means the AI assumes it is safe sooner while the shield is still unfolding.")
                    addRow("Minimum Vent Flux", editorState.minVentLevel, "%  ",
                        "The lowest flux percentage required for the AI to consider venting.")
                    addRow("Acceptable Vent Armor Dmg", editorState.maxArmorDmg, "%  ",
                        "Maximum predicted armor damage (as a % of total armor rating) the ship will tolerate taking during venting.")
                    addRow("Acceptable Vent Hull Dmg", editorState.maxHullDmg, "%  ",
                        "Maximum predicted hull damage (as a % of max hitpoints) the ship will tolerate taking during venting.")
                    addRow("Critical Hull Threshold", editorState.stopVenting, "%  ",
                        "If current hull falls below this %, the AI will refuse to take any hull damage to vent.")
                    addRow("Mobility Engage Threshold", editorState.maxFluxHarass, "%  ",
                        "The AI will only use mobility systems to aggressively rush enemies if its predicted future flux while holding its ground remains below this percentage.")
                    addRow("Aggressive Advance Threshold", editorState.forceAdvanceFlux, "%  ",
                        "The AI will advance as long as its predicted total flux while holding its ground stays below this percentage.")
                    addRow("Backoff Hard Flux Threshold", editorState.backoffHardflux, "%  ",
                        "The AI will backoff if its predicted hard flux while retreating exceeds this percentage.")
                    addRow("Backoff Total Flux Threshold", editorState.backoffFlux, "%  ",
                        "The AI will backoff if its predicted total flux while retreating exceeds this percentage.")
                    addRow("Full Disengage Threshold", editorState.disengageFlux, "%  ",
                        "The AI will disengage to vent if its predicted total flux while retreating exceeds this percentage.")
                    addRow("Disengage Recovery Threshold", editorState.reengageFlux, "%  ",
                        "If the ship was forced to disengage, it will not resume normal combat until its current flux drops below this percentage.")
                }

                Divider()

                // --- FOOTER: vanilla's dialog buttons (150 x 25, Orbitron 20, TL_BR), spaced evenly (CSS space-evenly:
                // the same gap at both edges and between the buttons) ---
                Row(Size.mixed(Axis.FillMax(), Axis.Exact(BUTTON_HEIGHT))) {
                    val buttonSize = Size.exact(BUTTON_WIDTH, BUTTON_HEIGHT)
                    FlexSpacer(1f)
                    Button("Reset", buttonSize, font = ButtonFont.ORBITRON_20, textAlign = TextAlign.Center,
                        cutStyle = CutStyle.TL_BR, shortcut = Keyboard.KEY_R) { editorState.resetToDefaults() }
                    FlexSpacer(1f)
                    Button("Save", buttonSize, font = ButtonFont.ORBITRON_20, textAlign = TextAlign.Center,
                        cutStyle = CutStyle.TL_BR, shortcut = Keyboard.KEY_G) { dialog.confirm() }
                    FlexSpacer(1f)
                    Button("Cancel", buttonSize, font = ButtonFont.ORBITRON_20, textAlign = TextAlign.Center,
                        cutStyle = CutStyle.TL_BR) { dialog.cancel() }
                    FlexSpacer(1f)
                }
            }
        }
    }
}


class ConfigUIState(private val currentConfig: CombatAIConfig, isAiEnabled: Boolean) {
    val isEnabled = UIState(isAiEnabled)
    // Formatters
    private fun toPctStr(f: Float) = (f * 100).roundToInt().toString()

    private fun parsePct(s: String, default: Float): Float {
        val clean = s.filter { it.isDigit() || it == '.' }
        return clean.toFloatOrNull()?.div(100f) ?: default
    }

    private fun parseFlt(s: String, default: Float): Float {
        return s.filter { it.isDigit() || it == '.' }.toFloatOrNull() ?: default
    }

    // UI States (holding only raw numbers)
    val bufferTime = UIState(currentConfig.bufferTime.toString())
    val safeShieldArc = UIState(currentConfig.safeShieldArc.toInt().toString())
    val minVentLevel = UIState(toPctStr(currentConfig.minVentLevel))
    val maxArmorDmg = UIState(toPctStr(currentConfig.maxArmorDamageLevelToVent))
    val maxHullDmg = UIState(toPctStr(currentConfig.maxHullDamageLevelToVent))
    val stopVenting = UIState(toPctStr(currentConfig.stopVentingBelowHullLevel))
    val maxFluxHarass = UIState(toPctStr(currentConfig.maxFluxLevelRaiseToHarass))
    val reengageFlux = UIState(toPctStr(currentConfig.reengageIfFluxDropsBelowLevel))
    val forceAdvanceFlux = UIState(toPctStr(currentConfig.forceAdvanceIfFluxBelowLevel))
    val disengageFlux = UIState(toPctStr(currentConfig.disengageIfFluxAboveLevel))
    val backoffFlux = UIState(toPctStr(currentConfig.backoffIfFluxAboveLevel))
    val backoffHardflux = UIState(toPctStr(currentConfig.backoffIfHardfluxAboveLevel))

    private val allStates = listOf(
        bufferTime, safeShieldArc, minVentLevel, maxArmorDmg, maxHullDmg, stopVenting,
        maxFluxHarass, reengageFlux, forceAdvanceFlux, disengageFlux, backoffFlux, backoffHardflux
    )

    // Strips out any characters that aren't digits or decimals
    fun sanitizeInputs() {
        allStates.forEach { state ->
            val clean = state.value.filter { it.isDigit() || it == '.' }
            if (state.value != clean) {
                state.value = clean
            }
        }
    }

    // Resets all UI fields to a fresh default configuration
    fun resetToDefaults() {
        val defaults = CombatAIConfig()
        bufferTime.value = defaults.bufferTime.toString()
        safeShieldArc.value = defaults.safeShieldArc.toInt().toString()
        minVentLevel.value = toPctStr(defaults.minVentLevel)
        maxArmorDmg.value = toPctStr(defaults.maxArmorDamageLevelToVent)
        maxHullDmg.value = toPctStr(defaults.maxHullDamageLevelToVent)
        stopVenting.value = toPctStr(defaults.stopVentingBelowHullLevel)
        maxFluxHarass.value = toPctStr(defaults.maxFluxLevelRaiseToHarass)
        reengageFlux.value = toPctStr(defaults.reengageIfFluxDropsBelowLevel)
        forceAdvanceFlux.value = toPctStr(defaults.forceAdvanceIfFluxBelowLevel)
        disengageFlux.value = toPctStr(defaults.disengageIfFluxAboveLevel)
        backoffFlux.value = toPctStr(defaults.backoffIfFluxAboveLevel)
        backoffHardflux.value = toPctStr(defaults.backoffIfHardfluxAboveLevel)
    }

    // Compiles everything back into a final Config
    fun buildConfig(): CombatAIConfig {
        return CombatAIConfig(
            bufferTime = parseFlt(bufferTime.value, currentConfig.bufferTime),
            safeShieldArc = parseFlt(safeShieldArc.value, currentConfig.safeShieldArc),
            minVentLevel = parsePct(minVentLevel.value, currentConfig.minVentLevel),
            maxArmorDamageLevelToVent = parsePct(maxArmorDmg.value, currentConfig.maxArmorDamageLevelToVent),
            maxHullDamageLevelToVent = parsePct(maxHullDmg.value, currentConfig.maxHullDamageLevelToVent),
            stopVentingBelowHullLevel = parsePct(stopVenting.value, currentConfig.stopVentingBelowHullLevel),
            maxFluxLevelRaiseToHarass = parsePct(maxFluxHarass.value, currentConfig.maxFluxLevelRaiseToHarass),
            reengageIfFluxDropsBelowLevel = parsePct(reengageFlux.value, currentConfig.reengageIfFluxDropsBelowLevel),
            forceAdvanceIfFluxBelowLevel = parsePct(forceAdvanceFlux.value, currentConfig.forceAdvanceIfFluxBelowLevel),
            disengageIfFluxAboveLevel = parsePct(disengageFlux.value, currentConfig.disengageIfFluxAboveLevel),
            backoffIfFluxAboveLevel = parsePct(backoffFlux.value, currentConfig.backoffIfFluxAboveLevel),
            backoffIfHardfluxAboveLevel = parsePct(backoffHardflux.value, currentConfig.backoffIfHardfluxAboveLevel)
        )
    }
}