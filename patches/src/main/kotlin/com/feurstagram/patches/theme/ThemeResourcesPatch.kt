package com.feurstagram.patches.theme

import app.morphe.patcher.patch.resourcePatch
import app.morphe.util.asSequence
import org.w3c.dom.Element

/**
 * Shared style resource IDs resolved during {@link themeResourcesPatch} so
 * {@link themePatch} can distinguish forced-dark vs forced-light wrappers
 * without relying on obfuscated method names.
 */
internal object ThemeResourceIds {
    @Volatile
    var darkSemanticStyleIds: Set<Int> = emptySet()

    @Volatile
    var iconBadgeAttrId: Int = 0

    @Volatile
    var heartDrawableIds: Set<Int> = emptySet()
}

private val DARK_STYLE_NAMES = setOf(
    "IgdsSemanticColorsDark",
    "IgdsPrismSemanticColorsExperimentDark",
)

private fun isFilledHeartDrawable(name: String): Boolean =
    name == "ufi_heart_icon" ||
        (name.contains("heart") && name.contains("filled") &&
            !name.contains("white") && !name.contains("arrow"))

private data class ThemeVariant(
    val id: String,
    val mode: String,
    val palette: PaletteSpec,
    val heartHex: String,
)

/**
 * Injects real {@code @color/feur_t_*} resources and {@code @style/FeurTheme_*} /
 * {@code @style/FeurDirect_*} overlays into {@code res/values/colors.xml} and
 * {@code res/values/styles.xml}.
 *
 * Why real {@code @color} entries (never inline hex literals inside styles):
 * Instagram's theme lookup helper ({@code LX/00TT->A0R/A0U/A0V/A0W}, 4,700+ call
 * sites) resolves {@code ?attr/igds_color_*} and passes {@code TypedValue.resourceId}
 * to {@code Context.getColor(int)}, while {@code A0S} reads {@code TypedValue.data}.
 * Referencing a real {@code @color/feur_t_*} resource ensures Android's
 * {@code AssetManager2} populates both fields simultaneously.
 */
internal val themeResourcesPatch = resourcePatch {
    execute {
        val knownAttrs = HashSet<String>()
        val darkStyleIds = HashSet<Int>()
        val heartDrawableIds = HashSet<Int>()
        var iconBadgeAttrId = 0

        // Read declared attr names, dark semantic style IDs, and heart/badge IDs
        // from public.xml (written by apktool/morphe when decoding resources.arsc).
        val publicXml = get("res/values/public.xml")
        if (publicXml.exists()) {
            document("res/values/public.xml").use { doc ->
                doc.documentElement.getElementsByTagName("public")
                    .asSequence()
                    .mapNotNull { it as? Element }
                    .forEach { el ->
                        val type = el.getAttribute("type")
                        val name = el.getAttribute("name")
                        if (type == "attr" && name.isNotEmpty()) {
                            knownAttrs.add(name)
                            if (name == "igds_color_icon_badge") {
                                val raw = el.getAttribute("id").removePrefix("0x")
                                raw.toLongOrNull(16)?.let { iconBadgeAttrId = it.toInt() }
                            }
                        } else if (type == "style" && name in DARK_STYLE_NAMES) {
                            val raw = el.getAttribute("id").removePrefix("0x")
                            raw.toLongOrNull(16)?.let { darkStyleIds.add(it.toInt()) }
                        } else if (type == "drawable" && isFilledHeartDrawable(name)) {
                            val raw = el.getAttribute("id").removePrefix("0x")
                            raw.toLongOrNull(16)?.let { heartDrawableIds.add(it.toInt()) }
                        }
                    }
            }
        }
        if (knownAttrs.isEmpty() && get("res/values/attrs.xml").exists()) {
            document("res/values/attrs.xml").use { doc ->
                doc.documentElement.getElementsByTagName("attr")
                    .asSequence()
                    .mapNotNull { (it as? Element)?.getAttribute("name") }
                    .filter { it.isNotEmpty() }
                    .forEach { knownAttrs.add(it) }
            }
        }
        ThemeResourceIds.darkSemanticStyleIds = darkStyleIds
        ThemeResourceIds.iconBadgeAttrId = iconBadgeAttrId
        ThemeResourceIds.heartDrawableIds = heartDrawableIds

        // Declare custom theme attributes decoupling Like hearts from notification badges.
        document("res/values/attrs.xml").use { doc ->
            val root = doc.documentElement
            val existingAttrs = root.getElementsByTagName("attr")
                .asSequence()
                .mapNotNull { (it as? Element)?.getAttribute("name") }
                .toHashSet()
            for (attrName in listOf("feur_like_heart_color", "feur_stock_heart_red")) {
                knownAttrs.add(attrName)
                if (!existingAttrs.add(attrName)) continue
                val el = doc.createElement("attr")
                el.setAttribute("name", attrName)
                el.setAttribute("format", "reference|color")
                root.appendChild(el)
            }
        }

        fun filterKnown(items: List<Pair<String, String>>) = items.filter { (attr, _) ->
            attr.startsWith("android:") || knownAttrs.isEmpty() || attr in knownAttrs
        }

        val validIgdsItems = filterKnown(ThemePaletteSpec.IGDS_STYLE_ITEMS)
        val validDirectItems = filterKnown(ThemePaletteSpec.DIRECT_STYLE_ITEMS)
        val validIconItems = filterKnown(ThemePaletteSpec.ICON_OPT_ITEMS)
        val validBadgeItems = filterKnown(ThemePaletteSpec.BADGE_OPT_ITEMS)
        val validHeartItems = filterKnown(ThemePaletteSpec.HEART_OPT_ITEMS)

        // Build all (presetId, mode, palette, heartHex) variants: dark, light, vivid, amoled.
        val variants = buildList {
            for (preset in ThemePaletteSpec.PRESETS) {
                add(ThemeVariant(preset.id, "dark", preset.dark, preset.heartDark))
                add(ThemeVariant(preset.id, "light", preset.light, preset.heartLight))
                if (preset.hasVividVariant) {
                    add(ThemeVariant(preset.id, "vivid", preset.vividDark, preset.heartDark))
                }
                if (preset.hasAmoledVariant) {
                    add(ThemeVariant(preset.id, "amoled", preset.dark.withAmoledSurfaces(), preset.heartDark))
                }
            }
        }

        document("res/values/colors.xml").use { doc ->
            val root = doc.documentElement
            val existing = root.getElementsByTagName("color")
                .asSequence()
                .mapNotNull { (it as? Element)?.getAttribute("name") }
                .toHashSet()

            fun addColor(name: String, hex: String) {
                if (!existing.add(name)) return
                val el = doc.createElement("color")
                el.setAttribute("name", name)
                el.textContent = hex
                root.appendChild(el)
            }

            addColor("feur_stock_heart_red_color", "#FFFF3040")

            for (v in variants) {
                for ((role, hex) in v.palette.roleMap()) {
                    addColor("feur_t_${v.id}_${v.mode}_$role", hex)
                }
                addColor("feur_t_${v.id}_${v.mode}_heart", v.heartHex)
            }
        }

        document("res/values/styles.xml").use { doc ->
            val root = doc.documentElement
            val existing = root.getElementsByTagName("style")
                .asSequence()
                .mapNotNull { (it as? Element)?.getAttribute("name") }
                .toHashSet()

            val stockRedExtra = listOf("feur_stock_heart_red" to "@color/feur_stock_heart_red_color")

            for (v in variants) {
                val prefix = "feur_t_${v.id}_${v.mode}_"
                appendOverlayStyle(
                    doc = doc,
                    root = root,
                    existing = existing,
                    styleName = "FeurTheme_${v.id}_${v.mode}",
                    colorPrefix = prefix,
                    items = validIgdsItems,
                    literalItems = stockRedExtra,
                )
                appendOverlayStyle(
                    doc = doc,
                    root = root,
                    existing = existing,
                    styleName = "FeurDirect_${v.id}_${v.mode}",
                    colorPrefix = prefix,
                    items = validDirectItems,
                )
                appendOverlayStyle(
                    doc = doc,
                    root = root,
                    existing = existing,
                    styleName = "FeurOpt_icons_${v.id}_${v.mode}",
                    colorPrefix = prefix,
                    items = validIconItems,
                )
                appendOverlayStyle(
                    doc = doc,
                    root = root,
                    existing = existing,
                    styleName = "FeurOpt_badges_${v.id}_${v.mode}",
                    colorPrefix = prefix,
                    items = validBadgeItems,
                )
                appendOverlayStyle(
                    doc = doc,
                    root = root,
                    existing = existing,
                    styleName = "FeurOpt_heart_${v.id}_${v.mode}",
                    colorPrefix = prefix,
                    items = validHeartItems,
                )
            }
        }

        // Convert hardcoded Prism ColorStateList selectors into theme-attribute
        // references so buttons and borderless links (e.g. "Follow", "Edit profile",
        // "Older posts") follow the runtime theme while staying stock on Default.
        rewriteColorSelector(
            path = "res/color/igds_prism_secondary_button_background_filled_dark.xml",
            defaultRef = "?attr/igds_color_secondary_button_background_strong",
            pressedRef = "?attr/igds_color_elevated_highlight_background",
            disabledRef = "?attr/igds_color_secondary_background",
            knownAttrs = knownAttrs,
        )
        rewriteColorSelector(
            path = "res/color/igds_prism_secondary_button_background_filled_light.xml",
            defaultRef = "?attr/igds_color_secondary_button_panavision",
            pressedRef = "?attr/igds_color_elevated_highlight_background",
            disabledRef = "?attr/igds_color_secondary_background",
            knownAttrs = knownAttrs,
        )
        for (linkSelector in listOf(
            "res/color/igds_prism_borderless_button_link_indigo.xml",
            "res/color/igds_prism_borderless_button_link_indigo_dark.xml",
            "res/color/igds_prism_indigo_primary_borderless_button_label.xml",
            "res/color/igds_prism_indigo_primary_borderless_button_label_dark.xml",
            "res/color/igds_prism_v2_borderless_button_link_indigo.xml",
            "res/color/igds_prism_v2_borderless_button_link_indigo_dark.xml",
            "res/color/igds_prism_v2_indigo_primary_borderless_button_label.xml",
        )) {
            rewriteColorSelector(
                path = linkSelector,
                defaultRef = "?attr/igds_color_link",
                pressedRef = "?attr/igds_color_link",
                disabledRef = "?attr/igds_color_link",
                knownAttrs = knownAttrs,
            )
        }
        rewriteColorSelector(
            path = "res/color/igds_prism_indigo_primary_button_background.xml",
            defaultRef = "?attr/igds_color_primary_button",
            pressedRef = "?attr/igds_color_primary_button",
            disabledRef = null,
            knownAttrs = knownAttrs,
        )
        rewriteColorSelector(
            path = "res/color/igds_prism_indigo_primary_button_background_dark.xml",
            defaultRef = "?attr/igds_color_primary_button",
            pressedRef = "?attr/igds_color_primary_button",
            disabledRef = null,
            knownAttrs = knownAttrs,
        )
        rewriteColorSelector(
            path = "res/color/igds_prism_indigo_primary_button_label.xml",
            defaultRef = "?attr/igds_color_text_on_color",
            pressedRef = "?attr/igds_color_text_on_color",
            disabledRef = null,
            knownAttrs = knownAttrs,
        )

        // Convert hardcoded @color/badge_color in unread-count badges to ?attr/igds_color_list_badge
        // so "Tint notification badges" recolours them while staying stock blue when disabled.
        if (knownAttrs.isEmpty() || "igds_color_list_badge" in knownAttrs) {
            for (badgePath in listOf(
                "res/drawable/badge_background.xml",
                "res/drawable/badge_background_round_rect.xml",
            )) {
                rewriteShapeSolidColor(badgePath, "?attr/igds_color_list_badge")
            }
        }
    }
}

private fun app.morphe.patcher.patch.ResourcePatchContext.rewriteShapeSolidColor(
    path: String,
    colorRef: String,
) {
    val file = get(path)
    if (!file.exists()) return
    document(path).use { doc ->
        doc.documentElement.getElementsByTagName("solid")
            .asSequence()
            .mapNotNull { it as? Element }
            .forEach { solid ->
                if (solid.hasAttribute("android:color")) {
                    solid.setAttribute("android:color", colorRef)
                }
            }
    }
}

private fun app.morphe.patcher.patch.ResourcePatchContext.rewriteColorSelector(
    path: String,
    defaultRef: String,
    pressedRef: String?,
    disabledRef: String?,
    knownAttrs: Set<String>,
) {
    fun usable(ref: String?): String? {
        if (ref == null) return null
        val attr = ref.removePrefix("?attr/")
        return if (knownAttrs.isEmpty() || attr in knownAttrs) ref else null
    }
    val def = usable(defaultRef) ?: return
    val file = get(path)
    if (!file.exists()) return
    document(path).use { doc ->
        doc.documentElement.getElementsByTagName("item")
            .asSequence()
            .mapNotNull { it as? Element }
            .forEach { item ->
                val pressed = item.getAttribute("android:state_pressed") == "true"
                val disabled = item.getAttribute("android:state_enabled") == "false"
                val replacement = when {
                    pressed -> usable(pressedRef)
                    disabled -> usable(disabledRef)
                    else -> def
                }
                if (replacement != null) {
                    item.setAttribute("android:color", replacement)
                }
            }
    }
}

private fun appendOverlayStyle(
    doc: org.w3c.dom.Document,
    root: Element,
    existing: MutableSet<String>,
    styleName: String,
    colorPrefix: String,
    items: List<Pair<String, String>>,
    literalItems: List<Pair<String, String>> = emptyList(),
) {
    if (!existing.add(styleName) || (items.isEmpty() && literalItems.isEmpty())) return
    val style = doc.createElement("style")
    style.setAttribute("name", styleName)
    for ((attr, role) in items) {
        val item = doc.createElement("item")
        item.setAttribute("name", attr)
        item.textContent = "@color/$colorPrefix$role"
        style.appendChild(item)
    }
    for ((attr, value) in literalItems) {
        val item = doc.createElement("item")
        item.setAttribute("name", attr)
        item.textContent = value
        style.appendChild(item)
    }
    root.appendChild(style)
}
