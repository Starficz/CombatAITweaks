package org.starficz.combataitweaks.ui

import com.fs.starfarer.api.ui.CutStyle
import com.fs.starfarer.api.ui.UIPanelAPI
import com.fs.starfarer.loading.specs.HullVariantSpec
import org.lwjgl.input.Keyboard
import org.starficz.combataitweaks.ReflectionUtils.invoke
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
import org.starficz.starui.modifier.Modifier
import org.starficz.starui.modifier.align
import org.starficz.starui.modifier.border
import org.starficz.starui.vanilla.ButtonFont
import org.starficz.starui.vanilla.Font
import org.starficz.starui.vanilla.HoloBackground
import org.starficz.starui.window.DialogStatic
import org.starficz.starui.window.showDialog
import java.awt.Color

/**
 * The refit screen's "AI Config" dialog: whether this ship flies CAT's AI. Only the enable toggle for now (v3.5
 * decision 5); CAT's tuning values get exposed here later, from the one typed config (docs/v3.5-refactor-plan.md 4.4b),
 * as rows in the settings column below the toggle.
 */
class ConfigDialog() {
    companion object {
        const val ENABLE_CAT_AI_TAG = "cat_custom_ai_enabled"
        /** v2's per-ship settings (12 knobs, gone in v3.5); removed from a variant when it is saved. */
        private const val LEGACY_CONFIG_TAG_PREFIX = "cat_config:"
        private const val CONTENT_WIDTH = 580f
        private const val BUTTON_WIDTH = 150f
        private const val BUTTON_HEIGHT = 25f
    }

    fun show() {
        val refitTab = StarUIManager.currentCoreUITabPanel ?: return
        val refitPanel = refitTab.invoke("getRefitPanel") as UIPanelAPI
        val shipDisplay = refitPanel.invoke("getShipDisplay") as UIPanelAPI
        val baseVariant = shipDisplay.invoke("getCurrentVariant") as HullVariantSpec

        val isEnabled = UIState(baseVariant.hasTag(ENABLE_CAT_AI_TAG))

        fun save() {
            val tagsToDrop = baseVariant.tags.filter { it.startsWith(LEGACY_CONFIG_TAG_PREFIX) || it == ENABLE_CAT_AI_TAG }
            tagsToDrop.forEach { baseVariant.tags.remove(it) }
            if (isEnabled.value || baseVariant.hullSpec.sourceMod?.id == "SCY")
                baseVariant.addTag(ENABLE_CAT_AI_TAG)
            if (baseVariant.hullSpec.isPhase)
                baseVariant.removeTag(ENABLE_CAT_AI_TAG)

            refitPanel.invoke("syncWithCurrentVariant")
        }

        // Vanilla's dialog window (dim, modal, Escape cancels), opaque so the refit screen doesn't show through, and
        // without the burst of static (that belongs to the campaign's dialogs, not the refit screen). Its own button
        // row is off: Save and Cancel share one row at the bottom of the content.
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
                horizontalAlignment = Alignment.CenterHorizontally,
                spacing = 10f
            ) {
                // --- HEADER ---
                Text("Combat AI Tweaks Configuration", font = Font.ORBITRON_24)
                Divider()

                // --- DESCRIPTION ---
                Column(spacing = 6f) {
                    val descColor = Color.LIGHT_GRAY
                    val descSize = Size.mixed(Axis.Exact(CONTENT_WIDTH), Axis.WrapContent)
                    Text("Ships with the Custom Combat AI fly vanilla's AI, steered by a fleet planner. Throughout the battle it simulates the next ten seconds of the battle for each ship's options: holding, dropping shields, venting, when to retreat and which target to pick.", descSize, color = descColor)
                    Text("It picks the plan with the best trade: damage dealt to the enemy against armor and hull lost, with lost hull and lost ships weighed heaviest. It stays aggressive unless the forecast shows that backing off or venting pays.", descSize, color = descColor)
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
                else AreaCheckbox("Enable Custom Combat AI for this ship", bind = isEnabled, size = Size.exact(300f, 30f))

                Divider()

                // --- FOOTER: vanilla's dialog buttons (150 x 25, Orbitron 20, TL_BR), spaced evenly (CSS space-evenly:
                // the same gap at both edges and between the buttons) ---
                Row(Size.mixed(Axis.FillMax(), Axis.Exact(BUTTON_HEIGHT))) {
                    val buttonSize = Size.exact(BUTTON_WIDTH, BUTTON_HEIGHT)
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
