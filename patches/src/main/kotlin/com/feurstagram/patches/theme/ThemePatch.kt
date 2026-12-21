package com.feurstagram.patches.theme

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.feurstagram.patches.restart.restartRelayPatch
import com.feurstagram.patches.shared.Constants.COMPATIBILITY_INSTAGRAM
import com.feurstagram.patches.shared.Constants.EXTENSION

private const val THEMES_CLASS = "Lcom/feurstagram/extension/Themes;"
private const val CONTEXT = "Landroid/content/Context;"
private const val RESOURCES = "Landroid/content/res/Resources;"
private const val THEME = "Landroid/content/res/Resources\$Theme;"
private const val DIRECT_THREAD_THEME_INFO = "Lcom/instagram/direct/model/DirectThreadThemeInfo;"

private val COMPOSE_PRISM_CLASSES = listOf(
    "Lcom/instagram/compose/core/theme/BasePrismColors;",
    "Lcom/instagram/compose/core/theme/BasePrismColorsV2;",
)

private fun MethodReference.isApplyStyle(): Boolean =
    definingClass == THEME && name == "applyStyle" &&
        parameterTypes.size == 2 && parameterTypes[0].toString() == "I" && parameterTypes[1].toString() == "Z"

private fun MethodReference.isContextThemeWrapperInit(): Boolean =
    definingClass == "Landroid/view/ContextThemeWrapper;" && name == "<init>"

/**
 * Instagram's central IGDS Prism style overlay applicator ({@code LX/00UI->A04} on 459,
 * {@code LX/02b2->A04} on 458): the unique {@code (Context)V} method that applies 4+
 * IGDS Prism style overlays onto {@code context.getTheme()}. Its sibling
 * {@code (Context)Context} methods wrap sub-contexts in forced-dark / forced-light
 * {@code ContextThemeWrapper} instances.
 */
internal object ThemeStyleManagerFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf(CONTEXT),
    custom = { method, classDef ->
        classDef.type.startsWith("LX/") &&
            (method.implementation?.instructions?.count {
                ((it as? ReferenceInstruction)?.reference as? MethodReference)?.isApplyStyle() == true
            } ?: 0) >= 4
    },
)

/**
 * Direct Messages thread theme wrapper ({@code LX/03Wt->A00} on 459, {@code LX/06Hw->A00} on 458):
 * takes {@code DirectThreadThemeInfo}, constructs a {@code ContextThemeWrapper} with
 * {@code DirectDarkMode}/{@code DirectLightMode}, and calls {@code Theme.applyStyle}.
 */
internal object DmThemeWrapperFingerprint : Fingerprint(
    custom = { method, _ ->
        val hasParam = method.parameterTypes.any { it.toString() == DIRECT_THREAD_THEME_INFO }
        val insns = if (hasParam) method.implementation?.instructions else null
        if (insns == null) {
            false
        } else {
            var hasCtw = false
            var hasApply = false
            for (insn in insns) {
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: continue
                if (ref.isContextThemeWrapperInit()) hasCtw = true
                if (ref.isApplyStyle()) hasApply = true
                if (hasCtw && hasApply) break
            }
            hasCtw && hasApply
        }
    },
)

/**
 * Direct Messages outgoing bubble gradient resolver ({@code LX/03Wu->A00} on 459,
 * {@code LX/06IB->A00} on 458): unique method returning {@code int[]} with parameters
 * {@code (Context, DirectThreadThemeInfo, boolean)}.
 */
internal object DmBubbleGradientFingerprint : Fingerprint(
    returnType = "[I",
    parameters = listOf(CONTEXT, DIRECT_THREAD_THEME_INFO, "Z"),
)

@Suppress("unused")
val themePatch = bytecodePatch(
    name = "Themes",
    description = "Adds runtime-switchable colour themes (AMOLED Black, Purple, Gold, " +
        "Pink, Green, Ocean Blue, Crimson Red) with WCAG-verified contrast across dark " +
        "and light modes, plus individual toggles for vivid or AMOLED dark surfaces, " +
        "default DM bubbles, active icons, story rings, notification badges, and like hearts.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_INSTAGRAM)

    dependsOn(themeResourcesPatch, restartRelayPatch)

    extendWith(EXTENSION)

    execute {
        hookStyleOverlayManager()
        rewriteDirectColorLookups()
        hookComposePrismColors()
        hookDirectMessages()
        hookStoryRings()
        hookLikeHearts()
        hookFollowButtonUnknownGuard()
    }
}

private fun BytecodePatchContext.hookStyleOverlayManager() {
    val managerClass = mutableClassDefBy(ThemeStyleManagerFingerprint.classDef)
    val applyOverlaysName = ThemeStyleManagerFingerprint.method.name

    // 1. Auto day/night Activity overlay applicator: LX/00UI->A04(Context)V
    val applyMethod = managerClass.methods.first {
        it.name == applyOverlaysName && it.returnType == "V" &&
            it.parameterTypes.size == 1 && it.parameterTypes[0].toString() == CONTEXT
    }
    val ctxReg = parameterRegister(applyMethod, 0)
    insertBeforeReturns(applyMethod, Opcode.RETURN_VOID) { _ ->
        if (ctxReg <= 15) {
            "invoke-static { v$ctxReg }, $THEMES_CLASS->applyTheme($CONTEXT)V"
        } else {
            "invoke-static/range { v$ctxReg .. v$ctxReg }, $THEMES_CLASS->applyTheme($CONTEXT)V"
        }
    }

    // 2. Sibling forced-dark / forced-light ContextThemeWrapper helpers (A01 / A03).
    val darkStyleIds = ThemeResourceIds.darkSemanticStyleIds
    for (sibling in managerClass.methods) {
        if (sibling.returnType != CONTEXT || sibling.parameterTypes.size != 1 ||
            sibling.parameterTypes[0].toString() != CONTEXT
        ) {
            continue
        }
        val insns = sibling.implementation?.instructions ?: continue
        val createsWrapper = insns.any {
            ((it as? ReferenceInstruction)?.reference as? MethodReference)?.isContextThemeWrapperInit() == true
        }
        if (!createsWrapper) continue

        val isDarkWrapper = if (darkStyleIds.isNotEmpty()) {
            insns.any { it is NarrowLiteralInstruction && it.narrowLiteral in darkStyleIds }
        } else {
            // Structural fallback: forced-dark wrapper calls (Context, int, boolean)Z
            // whereas forced-light wrapper calls (Context)Z.
            insns.any { insn ->
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                ref != null && ref.returnType == "Z" && ref.parameterTypes.size == 3 &&
                    ref.parameterTypes[0].toString() == CONTEXT &&
                    ref.parameterTypes[1].toString() == "I" &&
                    ref.parameterTypes[2].toString() == "Z"
            }
        }
        val hookName = if (isDarkWrapper) "applyDarkTheme" else "applyLightTheme"
        insertBeforeReturns(sibling, Opcode.RETURN_OBJECT) { retInsn ->
            val retReg = (retInsn as OneRegisterInstruction).registerA
            if (retReg <= 15) {
                "invoke-static { v$retReg }, $THEMES_CLASS->$hookName($CONTEXT)V"
            } else {
                "invoke-static/range { v$retReg .. v$retReg }, $THEMES_CLASS->$hookName($CONTEXT)V"
            }
        }
    }
}

private fun BytecodePatchContext.rewriteDirectColorLookups() {
    classDefForEach classes@{ classDef ->
        if (classDef.type.startsWith("Lcom/feurstagram/extension/")) return@classes

        val touchesGetColor = classDef.methods.any { method ->
            method.implementation?.instructions?.any { insn ->
                isVirtualGetColor(insn)
            } == true
        }
        if (!touchesGetColor) return@classes

        mutableClassDefBy(classDef).methods.forEach methods@{ method ->
            method.implementation ?: return@methods
            val targets = method.instructions.withIndex().filter { (_, insn) ->
                isVirtualGetColor(insn)
            }.map { it.index }

            for (index in targets) {
                val insn = method.instructions[index]
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                val staticSig = when {
                    ref.definingClass == CONTEXT && ref.parameterTypes.size == 1 ->
                        "$THEMES_CLASS->getColor(${CONTEXT}I)I"
                    ref.definingClass == RESOURCES && ref.parameterTypes.size == 1 ->
                        "$THEMES_CLASS->getColor(${RESOURCES}I)I"
                    ref.definingClass == RESOURCES && ref.parameterTypes.size == 2 ->
                        "$THEMES_CLASS->getColor(${RESOURCES}I$THEME)I"
                    else -> continue
                }

                when (insn.opcode) {
                    Opcode.INVOKE_VIRTUAL -> {
                        val five = insn as FiveRegisterInstruction
                        val regs = when (five.registerCount) {
                            2 -> "v${five.registerC}, v${five.registerD}"
                            3 -> "v${five.registerC}, v${five.registerD}, v${five.registerE}"
                            else -> continue
                        }
                        method.replaceInstruction(index, "invoke-static { $regs }, $staticSig")
                    }
                    Opcode.INVOKE_VIRTUAL_RANGE -> {
                        val range = insn as RegisterRangeInstruction
                        val start = range.startRegister
                        val end = start + range.registerCount - 1
                        method.replaceInstruction(
                            index,
                            "invoke-static/range { v$start .. v$end }, $staticSig",
                        )
                    }
                    else -> Unit
                }
            }
        }
    }
}

private fun isVirtualGetColor(insn: Any): Boolean {
    if (insn !is ReferenceInstruction) return false
    if (insn.opcode != Opcode.INVOKE_VIRTUAL && insn.opcode != Opcode.INVOKE_VIRTUAL_RANGE) return false
    val ref = insn.reference as? MethodReference ?: return false
    if (ref.name != "getColor" || ref.returnType != "I") return false
    if (ref.definingClass == CONTEXT && ref.parameterTypes.size == 1 &&
        ref.parameterTypes[0].toString() == "I"
    ) {
        return true
    }
    if (ref.definingClass == RESOURCES) {
        val params = ref.parameterTypes
        if (params.size == 1 && params[0].toString() == "I") return true
        if (params.size == 2 && params[0].toString() == "I" && params[1].toString() == THEME) return true
    }
    return false
}

private fun BytecodePatchContext.hookComposePrismColors() {
    val targetTypes = COMPOSE_PRISM_CLASSES.toSet()
    classDefForEach { classDef ->
        if (classDef.type !in targetTypes) return@classDefForEach
        val mutable = mutableClassDefBy(classDef)

        // Strip ACC_FINAL from static Color (long) fields so Themes.applyComposeColors()
        // can update them cleanly at class-init time across all ART versions.
        for (field in mutable.staticFields) {
            if (field.type == "J" && (field.accessFlags and AccessFlags.FINAL.value) != 0) {
                field.accessFlags = field.accessFlags and AccessFlags.FINAL.value.inv()
            }
        }

        val clinit = mutable.methods.firstOrNull { it.name == "<clinit>" } ?: return@classDefForEach
        insertBeforeReturns(clinit, Opcode.RETURN_VOID) {
            "invoke-static { }, $THEMES_CLASS->applyComposeColors()V"
        }
    }
}

private fun BytecodePatchContext.hookDirectMessages() {
    // 1. DM thread chrome overlay (for default theme, incl. singleton "3259963564026002").
    DmThemeWrapperFingerprint.methodOrNull?.let { wrapper ->
        // Resolve the obfuscated DirectThreadThemeInfo theme-ID field name (read
        // right before CONST_STRING "788274591712841") and stamp it into Themes.
        resolveDirectThemeIdFieldName(wrapper)?.let { fieldName ->
            patchDirectThemeIdFieldStub(fieldName)
        }

        val paramIndex = wrapper.parameterTypes.indexOfFirst { it.toString() == DIRECT_THREAD_THEME_INFO }
        if (paramIndex >= 0) {
            val infoReg = parameterRegister(wrapper, paramIndex)
            val applyIndices = wrapper.instructions.withIndex().filter { (_, insn) ->
                insn.opcode == Opcode.INVOKE_VIRTUAL &&
                    ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.isApplyStyle() == true
            }.map { it.index }

            // Replace applyStyle 1-for-1 first so indices stay exact, then prepend entry hook.
            for (index in applyIndices) {
                val five = wrapper.instructions[index] as FiveRegisterInstruction
                wrapper.replaceInstruction(
                    index,
                    "invoke-static { v${five.registerC}, v${five.registerD}, v${five.registerE} }, " +
                        "$THEMES_CLASS->applyDirectStyle(${THEME}IZ)V",
                )
            }
            if (applyIndices.isNotEmpty()) {
                wrapper.addInstructions(
                    0,
                    "invoke-static/range { v$infoReg .. v$infoReg }, " +
                        "$THEMES_CLASS->enterDirectTheme(Ljava/lang/Object;)V",
                )
            }
        }
    }

    // 2. Default DM outgoing bubble gradient (LX/03Wu->A00, gated by Tint default DM bubbles).
    DmBubbleGradientFingerprint.methodOrNull?.let { bubbleMethod ->
        val impl = bubbleMethod.implementation
            ?: throw PatchException("DM bubble gradient method has no implementation")
        val paramSlots = totalParameterSlots(bubbleMethod)
        if (impl.registerCount <= paramSlots) {
            throw PatchException("DM bubble gradient method has no free local register")
        }
        val ctxReg = parameterRegister(bubbleMethod, 0)
        val infoReg = parameterRegister(bubbleMethod, 1)
        val darkReg = parameterRegister(bubbleMethod, 2)
        val invoke = if (ctxReg <= 15 && infoReg <= 15 && darkReg <= 15) {
            "invoke-static { v$ctxReg, v$infoReg, v$darkReg }, " +
                "$THEMES_CLASS->defaultDmBubbleGradient(${CONTEXT}Ljava/lang/Object;Z)[I"
        } else {
            "invoke-static/range { v$ctxReg .. v$darkReg }, " +
                "$THEMES_CLASS->defaultDmBubbleGradient(${CONTEXT}Ljava/lang/Object;Z)[I"
        }
        bubbleMethod.addInstructionsWithLabels(
            0,
            """
                $invoke
                move-result-object v0
                if-eqz v0, :instagram
                return-object v0
            """,
            ExternalLabel("instagram", bubbleMethod.getInstruction(0)),
        )
    }

    // 3. DirectThreadThemeInfo colour extractor helper (LX/03Wv on 459, LX/06ID on 458):
    //    - (DirectThreadThemeInfo, Z)[I -> outgoing DM bubble gradient
    //    - (DirectThreadThemeInfo, Z)I  -> composer camera circle & DM accent (non-zero only)
    classDefForEach helpers@{ classDef ->
        if (!classDef.type.startsWith("LX/")) return@helpers
        var intMethods = 0
        var arrMethods = 0
        for (m in classDef.methods) {
            val p = m.parameterTypes
            if (p.size == 2 && p[0].toString() == DIRECT_THREAD_THEME_INFO && p[1].toString() == "Z") {
                if (m.returnType == "I") intMethods++
                if (m.returnType == "[I") arrMethods++
            }
        }
        if (intMethods < 2 || arrMethods < 1) return@helpers

        val mutable = mutableClassDefBy(classDef)
        for (m in mutable.methods) {
            val p = m.parameterTypes
            if (p.size != 2 || p[0].toString() != DIRECT_THREAD_THEME_INFO || p[1].toString() != "Z") {
                continue
            }
            val impl = m.implementation ?: continue
            val infoReg = parameterRegister(m, 0)
            val darkReg = parameterRegister(m, 1)
            if (m.returnType == "[I") {
                if (impl.registerCount <= totalParameterSlots(m)) continue
                val call = if (infoReg <= 15 && darkReg <= 15) {
                    "invoke-static { v$infoReg, v$darkReg }, " +
                        "$THEMES_CLASS->defaultDmBubbleGradient(Ljava/lang/Object;Z)[I"
                } else {
                    "invoke-static/range { v$infoReg .. v$darkReg }, " +
                        "$THEMES_CLASS->defaultDmBubbleGradient(Ljava/lang/Object;Z)[I"
                }
                m.addInstructionsWithLabels(
                    0,
                    """
                        $call
                        move-result-object v0
                        if-eqz v0, :instagram
                        return-object v0
                    """,
                    ExternalLabel("instagram", m.getInstruction(0)),
                )
            } else if (m.returnType == "I" && infoReg <= 15 && darkReg <= 15) {
                insertBeforeReturns(m, Opcode.RETURN) { retInsn ->
                    val retReg = (retInsn as OneRegisterInstruction).registerA
                    """
                        invoke-static { v$infoReg, v$darkReg, v$retReg }, $THEMES_CLASS->overrideDirectThemeColor(Ljava/lang/Object;ZI)I
                        move-result v$retReg
                    """
                }
            }
        }
    }
}

private fun BytecodePatchContext.hookStoryRings() {
    // 1. RingSpecImpl.<init>: replace unseen default ring hex list while leaving
    //    Close Friends, Live, Exclusive, and custom rings untouched.
    classDefForEach ringSpec@{ classDef ->
        if (classDef.type != "Lcom/instagram/api/schemas/RingSpecImpl;") return@ringSpec
        val mutable = mutableClassDefBy(classDef)
        for (init in mutable.methods) {
            if (init.name != "<init>" || init.implementation == null) continue
            val nameIdx = init.parameterTypes.indexOfFirst { it.toString() == "Ljava/lang/String;" }
            val colorsIdx = init.parameterTypes.indexOfFirst { it.toString() == "Ljava/util/List;" }
            if (nameIdx < 0 || colorsIdx < 0) continue
            val nameReg = parameterRegister(init, nameIdx)
            val colorsReg = parameterRegister(init, colorsIdx)
            if (nameReg > 15 || colorsReg > 15) continue
            val putIdx = init.instructions.indexOfFirst { insn ->
                insn.opcode == Opcode.IPUT_OBJECT &&
                    (insn as? TwoRegisterInstruction)?.registerA == colorsReg &&
                    ((insn as? ReferenceInstruction)?.reference as? FieldReference)?.type == "Ljava/util/List;"
            }
            if (putIdx >= 0) {
                init.addInstructions(
                    putIdx,
                    """
                        invoke-static { v$nameReg, v$colorsReg }, $THEMES_CLASS->overrideStoryRingSpecColors(Ljava/lang/String;Ljava/util/List;)Ljava/util/List;
                        move-result-object v$colorsReg
                    """,
                )
            }
        }
    }

    // 2. GradientSpinner: intercept int[] gradient writes and in-place attribute-array fills.
    classDefForEach spinner@{ classDef ->
        if (classDef.type != "Lcom/instagram/ui/widget/gradientspinner/GradientSpinner;") return@spinner
        val mutable = mutableClassDefBy(classDef)
        for (method in mutable.methods) {
            method.implementation ?: continue

            // 2a. Any IPUT_OBJECT writing an int[] gradient field.
            val putIndices = method.instructions.withIndex().filter { (_, insn) ->
                insn.opcode == Opcode.IPUT_OBJECT &&
                    ((insn as? ReferenceInstruction)?.reference as? FieldReference)?.type == "[I"
            }.map { it.index }.asReversed()
            for (index in putIndices) {
                val arrReg = (method.instructions[index] as TwoRegisterInstruction).registerA
                val call = if (arrReg <= 15) {
                    "invoke-static { v$arrReg }, $THEMES_CLASS->overrideStoryRingColors([I)[I"
                } else {
                    "invoke-static/range { v$arrReg .. v$arrReg }, $THEMES_CLASS->overrideStoryRingColors([I)[I"
                }
                method.addInstructions(
                    index,
                    """
                        $call
                        move-result-object v$arrReg
                    """,
                )
            }

            // 2b. Static helper calls (Context, AttributeSet, int[], int)V populating a spinner array in-place.
            val fillIndices = method.instructions.withIndex().filter { (_, insn) ->
                (insn.opcode == Opcode.INVOKE_STATIC || insn.opcode == Opcode.INVOKE_STATIC_RANGE) &&
                    ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.let { ref ->
                        ref.returnType == "V" && ref.parameterTypes.size == 4 &&
                            ref.parameterTypes[0].toString() == CONTEXT &&
                            ref.parameterTypes[1].toString() == "Landroid/util/AttributeSet;" &&
                            ref.parameterTypes[2].toString() == "[I" &&
                            ref.parameterTypes[3].toString() == "I"
                    } == true
            }.map { it.index }.asReversed()
            for (index in fillIndices) {
                val insn = method.instructions[index]
                val arrReg = when (insn.opcode) {
                    Opcode.INVOKE_STATIC -> (insn as FiveRegisterInstruction).registerE
                    Opcode.INVOKE_STATIC_RANGE -> (insn as RegisterRangeInstruction).startRegister + 2
                    else -> continue
                }
                val call = if (arrReg <= 15) {
                    "invoke-static { v$arrReg }, $THEMES_CLASS->overrideStoryRingColorsInPlace([I)V"
                } else {
                    "invoke-static/range { v$arrReg .. v$arrReg }, $THEMES_CLASS->overrideStoryRingColorsInPlace([I)V"
                }
                method.addInstructions(index + 1, call)
            }
        }
    }
}

private fun BytecodePatchContext.hookLikeHearts() {
    val badgeAttrId = ThemeResourceIds.iconBadgeAttrId
    val heartIds = ThemeResourceIds.heartDrawableIds
    if (badgeAttrId == 0 || heartIds.isEmpty()) return

    fun methodDrawsLikeHeart(method: Method): Boolean {
        val insns = method.implementation?.instructions ?: return false
        var hasBadgeAttr = false
        var hasHeartDrawable = false
        for (insn in insns) {
            if (insn.opcode != Opcode.CONST || insn !is NarrowLiteralInstruction) continue
            val lit = insn.narrowLiteral
            if (lit == badgeAttrId) hasBadgeAttr = true
            if (lit in heartIds) hasHeartDrawable = true
            if (hasBadgeAttr && hasHeartDrawable) return true
        }
        return false
    }

    classDefForEach classes@{ classDef ->
        if (classDef.type.startsWith("Lcom/feurstagram/extension/")) return@classes
        if (classDef.methods.none { methodDrawsLikeHeart(it) }) return@classes

        mutableClassDefBy(classDef).methods.forEach methods@{ method ->
            if (!methodDrawsLikeHeart(method)) return@methods
            val constIndices = method.instructions.withIndex().filter { (_, insn) ->
                insn.opcode == Opcode.CONST &&
                    insn is NarrowLiteralInstruction &&
                    insn.narrowLiteral == badgeAttrId
            }.map { it.index }.asReversed()

            for (index in constIndices) {
                val vReg = (method.instructions[index] as OneRegisterInstruction).registerA
                val call = if (vReg <= 15) {
                    "invoke-static { v$vReg }, $THEMES_CLASS->likeHeartAttr(I)I"
                } else {
                    "invoke-static/range { v$vReg .. v$vReg }, $THEMES_CLASS->likeHeartAttr(I)I"
                }
                method.addInstructions(
                    index + 1,
                    """
                        $call
                        move-result v$vReg
                    """,
                )
            }
        }
    }
}

private fun BytecodePatchContext.hookFollowButtonUnknownGuard() {
    var followStatusType: String? = null
    val helperCandidateTypes = HashSet<String>()

    // 1. Hook FollowButtonBase's 8-arg update method (HxM on 459, IHm on 458) so
    //    unresolved FollowStatusUnknown/UNSET buttons never render blank recycled pills.
    classDefForEach followBtn@{ classDef ->
        if (classDef.type != "Lcom/instagram/user/follow/FollowButtonBase;") return@followBtn
        for (field in classDef.instanceFields) {
            if (field.type.startsWith("LX/")) helperCandidateTypes.add(field.type)
        }
        val mutable = mutableClassDefBy(classDef)
        val updateMethod = mutable.methods.firstOrNull { m ->
            val p = m.parameterTypes
            m.returnType == "V" && p.size == 8 &&
                p[0].toString().startsWith("LX/") &&
                p[1].toString() == "Lcom/instagram/common/session/UserSession;" &&
                p[2].toString() == "Ljava/lang/String;" &&
                (3..7).all { p[it].toString() == "Z" }
        } ?: return@followBtn

        val impl = updateMethod.implementation ?: return@followBtn
        followStatusType = updateMethod.parameterTypes[0].toString()
        val thisReg = impl.registerCount - totalParameterSlots(updateMethod)
        val statusReg = parameterRegister(updateMethod, 0)
        val call = if (thisReg <= 15 && statusReg <= 15) {
            "invoke-static { v$thisReg, v$statusReg }, " +
                "$THEMES_CLASS->syncFollowButtonState(Landroid/widget/TextView;Ljava/lang/Object;)V"
        } else {
            "invoke-static/range { v$thisReg .. v$statusReg }, " +
                "$THEMES_CLASS->syncFollowButtonState(Landroid/widget/TextView;Ljava/lang/Object;)V"
        }
        insertBeforeReturns(updateMethod, Opcode.RETURN_VOID) { call }
    }

    val statusType = followStatusType ?: return

    // 2. Hook FollowButton's helper bind method (LX/08jk->A08 on 459, LX/07g3->A06 on 458)
    //    so an unresolved FollowStatus falls back to Instagram's in-memory UserCache
    //    via the helper's own resolve(UserSession, UserWrapper) method before binding.
    classDefForEach helper@{ classDef ->
        if (classDef.type !in helperCandidateTypes) return@helper
        if (!classDef.interfaces.contains("Landroid/view/View\$OnAttachStateChangeListener;")) {
            return@helper
        }
        val resolveMethod = classDef.methods.firstOrNull { m ->
            val p = m.parameterTypes
            m.returnType == statusType && p.size == 2 &&
                p[0].toString() == "Lcom/instagram/common/session/UserSession;" &&
                p[1].toString().startsWith("LX/")
        } ?: return@helper

        val userWrapperType = resolveMethod.parameterTypes[1].toString()
        val bindCandidate = classDef.methods.firstOrNull { m ->
            val p = m.parameterTypes
            m.returnType == "V" && p.size == 14 &&
                p[0].toString() == statusType &&
                p[2].toString() == "Lcom/instagram/common/session/UserSession;" &&
                p[3].toString() == userWrapperType &&
                (11..13).all { p[it].toString() == "Z" }
        } ?: return@helper

        val mutable = mutableClassDefBy(classDef)
        val bindMethod = mutable.methods.first {
            it.name == bindCandidate.name && it.parameterTypes == bindCandidate.parameterTypes
        }
        val impl = bindMethod.implementation ?: return@helper
        val thisReg = impl.registerCount - totalParameterSlots(bindMethod)
        val statusReg = parameterRegister(bindMethod, 0)
        val sessionReg = parameterRegister(bindMethod, 2)
        val userReg = parameterRegister(bindMethod, 3)
        if (thisReg < 3 || statusReg > 255 || sessionReg > 255 || userReg > 255) return@helper

        bindMethod.addInstructionsWithLabels(
            0,
            """
                invoke-static/range { v$statusReg .. v$statusReg }, $THEMES_CLASS->isUnknownFollowStatus(Ljava/lang/Object;)Z
                move-result v0
                if-eqz v0, :feur_status_ok
                if-eqz v$sessionReg, :feur_status_ok
                if-eqz v$userReg, :feur_status_ok
                move-object/from16 v0, v$thisReg
                move-object/from16 v1, v$sessionReg
                move-object/from16 v2, v$userReg
                invoke-virtual { v0, v1, v2 }, ${classDef.type}->${resolveMethod.name}(Lcom/instagram/common/session/UserSession;$userWrapperType)$statusType
                move-result-object v0
                if-eqz v0, :feur_status_ok
                move-object/from16 v$statusReg, v0
            """,
            ExternalLabel("feur_status_ok", bindMethod.getInstruction(0)),
        )
    }
}

private fun resolveDirectThemeIdFieldName(wrapper: MutableMethod): String? {
    val insns = wrapper.instructions
    for (i in 1 until insns.size) {
        val str = ((insns[i] as? ReferenceInstruction)?.reference as? StringReference)?.string
        if (str != "788274591712841") continue
        val prev = (insns[i - 1] as? ReferenceInstruction)?.reference as? FieldReference ?: continue
        if (prev.definingClass == DIRECT_THREAD_THEME_INFO && prev.type == "Ljava/lang/String;") {
            return prev.name
        }
    }
    return null
}

private fun BytecodePatchContext.patchDirectThemeIdFieldStub(fieldName: String) {
    classDefForEach { classDef ->
        if (classDef.type != THEMES_CLASS) return@classDefForEach
        val stub = mutableClassDefBy(classDef).methods
            .firstOrNull { it.name == "directThemeIdFieldName" } ?: return@classDefForEach
        stub.replaceInstruction(0, "const-string v0, \"$fieldName\"")
    }
}

private fun insertBeforeReturns(
    method: MutableMethod,
    returnOpcode: Opcode,
    smaliForReturn: (Any) -> String,
) {
    val indices = method.instructions.withIndex()
        .filter { (_, insn) -> insn.opcode == returnOpcode }
        .map { it.index }
        .asReversed()
    for (index in indices) {
        val insn = method.instructions[index]
        val retSmali = when (returnOpcode) {
            Opcode.RETURN_VOID -> "return-void"
            Opcode.RETURN -> "return v${(insn as OneRegisterInstruction).registerA}"
            Opcode.RETURN_OBJECT -> "return-object v${(insn as OneRegisterInstruction).registerA}"
            else -> throw PatchException("Unsupported return opcode: $returnOpcode")
        }
        val lines = smaliForReturn(insn).lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) continue
        // Replace the return instruction at `index` with the first injected instruction
        // so any branch label targeting that return lands on our hook rather than skipping it.
        method.replaceInstruction(index, lines.first())
        val tail = (lines.drop(1) + retSmali).joinToString("\n")
        method.addInstructions(index + 1, tail)
    }
}

private fun totalParameterSlots(method: Method): Int {
    var slots = if ((method.accessFlags and AccessFlags.STATIC.value) != 0) 0 else 1
    for (param in method.parameterTypes) {
        val t = param.toString()
        slots += if (t == "J" || t == "D") 2 else 1
    }
    return slots
}

/** Absolute register number (`vN`) for the zero-based explicit parameter [paramIndex]. */
private fun parameterRegister(method: Method, paramIndex: Int): Int {
    val impl = method.implementation
        ?: throw PatchException("${method.definingClass}->${method.name} has no implementation")
    var reg = impl.registerCount - totalParameterSlots(method)
    if ((method.accessFlags and AccessFlags.STATIC.value) == 0) reg += 1 // skip `this`
    for (i in 0 until paramIndex) {
        val t = method.parameterTypes[i].toString()
        reg += if (t == "J" || t == "D") 2 else 1
    }
    return reg
}
