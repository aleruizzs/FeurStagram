package com.feurstagram.patches.privacy

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.feurstagram.patches.quoicouview.IgRecyclerViewAdapterFingerprint
import com.feurstagram.patches.quoicouview.addBridge
import com.feurstagram.patches.quoicouview.methodRef
import com.feurstagram.patches.quoicouview.params
import com.feurstagram.patches.shared.Constants.COMPATIBILITY_INSTAGRAM
import com.feurstagram.patches.shared.Constants.EXTENSION
import com.feurstagram.patches.shared.findDeadLowRegister
import com.feurstagram.patches.shared.invokeArgRegisterOrNull
import com.feurstagram.patches.shared.localRegisterCount
import com.feurstagram.patches.shared.matchedClassOrNull
import com.feurstagram.patches.shared.paramRegisterIndex
import com.feurstagram.patches.shared.paramTypes
import com.feurstagram.patches.shared.refOrNull
import com.feurstagram.patches.shared.replaceStaticStub
import com.feurstagram.patches.shared.thisRegisterIndex
import com.feurstagram.patches.shared.userClassType

private const val EPHEMERAL = "Lcom/feurstagram/extension/EphemeralMedia;"
private const val USER_SESSION = "Lcom/instagram/common/session/UserSession;"
private const val VISUAL_VIEWER = "Linstagram/features/direct/visual/internal/DirectVisualMessageViewerController;"

private object EphemeralMediaJsonParserFingerprint : Fingerprint(
    name = "unsafeParseFromJson",
    returnType = "Ljava/lang/Object;",
    strings = listOf("url_expire_at_secs", "tap_models", "view_mode", "seen_count"),
    custom = { method, _ -> method.parameterTypes.size == 1 },
)

private object ServerResponseParserWrapFingerprint : Fingerprint(
    strings = listOf("AutoResponseParserUtil.wrapStream"),
)

private object DirectItemFieldParserFingerprint : Fingerprint(
    returnType = "V",
    strings = listOf("item_id", "client_context", "timestamp", "hide_in_thread", "thread_key"),
    custom = { method, _ -> method.parameterTypes.size == 3 },
)

private object DirectItemJsonParserFingerprint : Fingerprint(
    name = "unsafeParseFromJson",
    returnType = "Ljava/lang/Object;",
    strings = listOf("item_id", "client_context", "hide_in_thread", "thread_key"),
    custom = { method, _ -> method.parameterTypes.size == 1 },
)

private object EphemeralSeenReceiptEventFingerprint : Fingerprint(
    strings = listOf("direct_v2/visual_threads/%s/item_seen/", "raven_media"),
)

@Suppress("unused")
val ephemeralMediaPatch = bytecodePatch(
    name = "Ephemeral media",
    description = "Ghost mode option to keep unexpired view-once and replay DM media permanent " +
        "in chat without sending opened receipts, and label them discreetly.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_INSTAGRAM)

    extendWith(EXTENSION)

    execute {
        val userType = userClassType()
        val itemIdField = resolveDirectItemIdFieldOrNull()
        wireSessionUserIdBridge()
        hookEphemeralJsonParser()
        hookReceiptSuppression(userType, itemIdField)
        hookAdapterRowBindForCaptions()
    }
}

private fun BytecodePatchContext.resolveDirectItemIdFieldOrNull(): FieldReference? {
    val parser = DirectItemFieldParserFingerprint.methodOrNull
        ?: DirectItemJsonParserFingerprint.methodOrNull
        ?: return null
    val code = parser.instructions.toList()
    val itemIdStrIdx = code.indexOfFirst { (it.refOrNull() as? StringReference)?.string == "item_id" }
    if (itemIdStrIdx < 0) return null
    return code.drop(itemIdStrIdx + 1).take(12).firstNotNullOfOrNull { insn ->
        if (insn.opcode == Opcode.IPUT_OBJECT) {
            (insn.refOrNull() as? FieldReference)?.takeIf { it.type == "Ljava/lang/String;" }
        } else null
    }
}

private fun BytecodePatchContext.wireSessionUserIdBridge() {
    val ext = mutableClassDefBy(EPHEMERAL)
    // UserSession -> userId
    val sessionClass = classDefBy(USER_SESSION)
    val getUserIdMethod = sessionClass.methods.firstOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.parameterTypes.isEmpty() &&
            it.returnType == "Ljava/lang/String;" && it.name == "getUserId"
    }
    val userIdField = sessionClass.fields.firstOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == "Ljava/lang/String;" && it.name == "userId"
    }
    if (getUserIdMethod != null) {
        ext.replaceStaticStub(
            "sessionUserId", 2,
            """
                if-eqz p0, :none
                check-cast p0, $USER_SESSION
                invoke-virtual { p0 }, $USER_SESSION->getUserId()Ljava/lang/String;
                move-result-object v0
                return-object v0
                :none
                const/4 v0, 0x0
                return-object v0
            """,
        )
    } else if (userIdField != null) {
        ext.replaceStaticStub(
            "sessionUserId", 2,
            """
                if-eqz p0, :none
                check-cast p0, $USER_SESSION
                iget-object v0, p0, ${userIdField.definingClass}->${userIdField.name}:Ljava/lang/String;
                return-object v0
                :none
                const/4 v0, 0x0
                return-object v0
            """,
        )
    }
}

private fun BytecodePatchContext.hookEphemeralJsonParser() {
    val parserMethod = EphemeralMediaJsonParserFingerprint.method
    val parserType = parserMethod.params.single()

    // Mark HTTP response parsers so we can distinguish server "permanent" from local cache.
    ServerResponseParserWrapFingerprint.methodOrNull?.apply {
        val code = instructions.toList()
        val callIdx = code.indexOfFirst { insn ->
            methodRef(insn.refOrNull())?.let {
                it.paramTypes == listOf("Ljava/io/InputStream;") && it.returnType == parserType
            } == true
        }
        if (callIdx >= 0 && callIdx + 1 < code.size && code[callIdx + 1].opcode == Opcode.MOVE_RESULT_OBJECT) {
            val reg = (code[callIdx + 1] as OneRegisterInstruction).registerA
            addInstructions(
                callIdx + 2,
                "invoke-static/range { v$reg .. v$reg }, $EPHEMERAL->markServerParser(Ljava/lang/Object;)V",
            )
        }
    }

    val code = parserMethod.instructions.toList()
    fun fieldAfter(key: String, type: String): FieldReference {
        val at = code.indexOfFirst { (it.refOrNull() as? StringReference)?.string == key }
        if (at < 0) throw PatchException("Ephemeral parser lost \"$key\"")
        return code.drop(at + 1).take(12).firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.IPUT_OBJECT) {
                (insn.refOrNull() as? FieldReference)?.takeIf { it.type == type }
            } else null
        } ?: throw PatchException("Ephemeral parser lost field write for \"$key\"")
    }

    val expireAtField = fieldAfter("url_expire_at_secs", "Ljava/lang/Long;")
    val viewModeField = fieldAfter("view_mode", "Ljava/lang/String;")
    val modelType = viewModeField.definingClass

    val owner = mutableClassDefBy(parserMethod.definingClass)
    owner.addBridge(
        "feurstagramTransformEphemeral",
        listOf("Ljava/lang/Object;", "Ljava/lang/Object;"),
        "V",
        registers = 4,
        """
            if-eqz p0, :done
            instance-of v0, p0, $modelType
            if-eqz v0, :done
            check-cast p0, $modelType
            iget-object v0, p0, ${expireAtField.definingClass}->${expireAtField.name}:Ljava/lang/Long;
            iget-object v1, p0, ${viewModeField.definingClass}->${viewModeField.name}:Ljava/lang/String;
            invoke-static { v0, v1, p1 }, $EPHEMERAL->transformViewMode(Ljava/lang/Long;Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/String;
            move-result-object v1
            iput-object v1, p0, ${viewModeField.definingClass}->${viewModeField.name}:Ljava/lang/String;
            :done
            return-void
        """,
        AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
    )

    val parserParamReg = parserMethod.paramRegisterIndex(0)
    val returns = code.withIndex()
        .filter { it.value.opcode == Opcode.RETURN_OBJECT }
        .map { it.index to (it.value as OneRegisterInstruction).registerA }
        .reversed()
    if (returns.isEmpty()) throw PatchException("Ephemeral parser has no return-object")

    for ((retIndex, retReg) in returns) {
        if (retReg <= 15 && parserParamReg <= 15) {
            parserMethod.addInstructions(
                retIndex,
                "invoke-static { v$retReg, v$parserParamReg }, ${parserMethod.definingClass}->feurstagramTransformEphemeral(Ljava/lang/Object;Ljava/lang/Object;)V",
            )
        } else if (parserMethod.localRegisterCount() >= 2) {
            // Copy into v0/v1 without ever overwriting retReg (the only live local at return-object).
            val callTarget = "${parserMethod.definingClass}->feurstagramTransformEphemeral(Ljava/lang/Object;Ljava/lang/Object;)V"
            val snippet = when (retReg) {
                0 -> "move-object/from16 v1, v$parserParamReg\ninvoke-static { v0, v1 }, $callTarget"
                1 -> "move-object/from16 v0, v$parserParamReg\ninvoke-static { v1, v0 }, $callTarget"
                else -> "move-object/from16 v0, v$retReg\nmove-object/from16 v1, v$parserParamReg\ninvoke-static { v0, v1 }, $callTarget"
            }
            parserMethod.addInstructions(retIndex, snippet)
        } else {
            throw PatchException("Ephemeral parser has insufficient registers for high-register bridge")
        }
    }
}

private fun BytecodePatchContext.hookReceiptSuppression(userType: String, itemIdField: FieldReference?) {
    val receiptMethod = EphemeralSeenReceiptEventFingerprint.methodOrNull ?: return
    val eventType = receiptMethod.instructions.firstNotNullOfOrNull { insn ->
        if (insn.opcode == Opcode.CHECK_CAST) (insn.refOrNull() as? TypeReference)?.type else null
    } ?: return

    val visualClass = classDefByOrNull(VISUAL_VIEWER)?.let { mutableClassDefBy(VISUAL_VIEWER) } ?: return
    val producer = visualClass.methods.firstOrNull { m ->
        val body = m.implementation?.instructions?.toList() ?: return@firstOrNull false
        body.any { (it.refOrNull() as? StringReference)?.string == "directVisualViewerSummaryLogger" } &&
            body.any { insn ->
                insn.opcode == Opcode.NEW_INSTANCE && (insn.refOrNull() as? TypeReference)?.type == eventType
            }
    } ?: return
    val code = producer.instructions.toList()
    val creationIdx = code.indexOfFirst { insn ->
        insn.opcode == Opcode.NEW_INSTANCE && (insn.refOrNull() as? TypeReference)?.type == eventType
    }
    if (creationIdx < 0) return

    val unseenIdx = (creationIdx - 1 downTo 0).firstOrNull { i ->
        (code[i].opcode == Opcode.INVOKE_VIRTUAL || code[i].opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
            methodRef(code[i].refOrNull())?.let {
                it.returnType == "Z" && it.paramTypes == listOf(userType)
            } == true
    } ?: return
    val unseenRef = methodRef(code[unseenIdx].refOrNull())!!

    // Wire DirectItem -> item_id bridge (prefers DirectItem's own getter returning itemIdField).
    val directItemType = unseenRef.definingClass
    val directItemClass = classDefByOrNull(directItemType)
    val idGetter = if (itemIdField != null && directItemClass != null) {
        directItemClass.methods.firstOrNull { m ->
            !AccessFlags.STATIC.isSet(m.accessFlags) && m.parameterTypes.isEmpty() &&
                m.returnType == "Ljava/lang/String;" &&
                m.implementation?.instructions?.lastOrNull { it.opcode == Opcode.IGET_OBJECT }
                    ?.let { (it.refOrNull() as? FieldReference)?.let { f -> f.definingClass == itemIdField.definingClass && f.name == itemIdField.name } } == true
        }
    } else null

    val ext = mutableClassDefBy(EPHEMERAL)
    if (idGetter != null) {
        ext.replaceStaticStub(
            "directItemId", 2,
            """
                if-eqz p0, :none
                instance-of v0, p0, $directItemType
                if-eqz v0, :none
                check-cast p0, $directItemType
                invoke-virtual { p0 }, $directItemType->${idGetter.name}()Ljava/lang/String;
                move-result-object v0
                return-object v0
                :none
                const/4 v0, 0x0
                return-object v0
            """,
        )
    } else if (itemIdField != null) {
        ext.replaceStaticStub(
            "directItemId", 2,
            """
                if-eqz p0, :none
                instance-of v0, p0, ${itemIdField.definingClass}
                if-eqz v0, :none
                check-cast p0, ${itemIdField.definingClass}
                iget-object v0, p0, ${itemIdField.definingClass}->${itemIdField.name}:Ljava/lang/String;
                return-object v0
                :none
                const/4 v0, 0x0
                return-object v0
            """,
        )
    }

    val itemStrIdx = (creationIdx - 1 downTo 0).firstOrNull { i ->
        (code[i].opcode == Opcode.INVOKE_VIRTUAL || code[i].opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
            methodRef(code[i].refOrNull())?.let {
                it.definingClass == directItemType &&
                    it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;"
            } == true
    } ?: return
    val itemReg = code[itemStrIdx].invokeArgRegisterOrNull(0) ?: return

    val sessionCallIdx = (itemStrIdx - 1 downTo 0).firstOrNull { i ->
        (code[i].opcode == Opcode.INVOKE_STATIC || code[i].opcode == Opcode.INVOKE_STATIC_RANGE) &&
            methodRef(code[i].refOrNull())?.parameterTypes?.firstOrNull()?.toString() == USER_SESSION
    } ?: return
    val sessionReg = code[sessionCallIdx].invokeArgRegisterOrNull(0) ?: return

    // 1. Mark locally viewed ephemeral items as read on this phone.
    val unseenMethod = mutableClassDefBy(directItemType).methods.singleOrNull {
        it.name == unseenRef.name && it.params == listOf(userType) && it.returnType == "Z"
    }
    if (unseenMethod != null && unseenMethod.localRegisterCount() >= 1) {
        val thisReg = unseenMethod.thisRegisterIndex()
        val userReg = unseenMethod.paramRegisterIndex(0)
        if (thisReg <= 15 && userReg <= 15) {
            unseenMethod.addInstructionsWithLabels(
                0,
                """
                    invoke-static { v$thisReg, v$userReg }, $EPHEMERAL->wasLocallyViewed(Ljava/lang/Object;Ljava/lang/Object;)Z
                    move-result v0
                    if-eqz v0, :native_unread
                    const/4 v0, 0x0
                    return v0
                """,
                ExternalLabel("native_unread", unseenMethod.getInstruction(0)),
            )
        }
    }

    // 2. Skip enqueueing the item_seen receipt while Keep view-once media is active.
    if (itemReg <= 15 && sessionReg <= 15) {
        val scratch = findDeadLowRegister(code, itemStrIdx, setOf(itemReg, sessionReg))
        if (scratch != null) {
            producer.addInstructionsWithLabels(
                itemStrIdx,
                """
                    invoke-static { v$sessionReg, v$itemReg }, $EPHEMERAL->shouldSuppressReceipt(Ljava/lang/Object;Ljava/lang/Object;)Z
                    move-result v$scratch
                    if-eqz v$scratch, :send_receipt
                    return-void
                """,
                ExternalLabel("send_receipt", producer.getInstruction(itemStrIdx)),
            )
        }
    }
}

private fun BytecodePatchContext.hookAdapterRowBindForCaptions() {
    val adapterType = matchedClassOrNull(IgRecyclerViewAdapterFingerprint)?.type ?: return
    val adapterClass = mutableClassDefBy(adapterType)
    val ctor = adapterClass.methods.singleOrNull { it.name == "<init>" && it.params.size == 1 } ?: return
    val builderType = ctor.params.single()
    val addDef = classDefBy(builderType).methods.singleOrNull {
        it.name != "<init>" && it.returnType == "V" && it.parameterTypes.size == 1 &&
            !it.params[0].startsWith("Ljava/") && !it.params[0].startsWith("Landroid/")
    } ?: return
    val defType = addDef.params.single()
    val defClass = classDefBy(defType)
    val createRow = defClass.methods.singleOrNull {
        it.params == listOf("Landroid/view/LayoutInflater;", "Landroid/view/ViewGroup;")
    } ?: return
    val holderType = createRow.returnType
    val bindRow = defClass.methods.singleOrNull {
        it.returnType == "V" && it.parameterTypes.size == 2 && it.params[0] == holderType
    } ?: return
    val itemViewField = classDefBy(holderType).fields.singleOrNull {
        it.type == "Landroid/view/View;" && !AccessFlags.STATIC.isSet(it.accessFlags)
    } ?: return

    adapterClass.addBridge(
        "feurstagramOnRowBound",
        listOf("Ljava/lang/Object;", "Ljava/lang/Object;"),
        "V",
        registers = 3,
        """
            if-eqz p0, :done
            check-cast p0, $holderType
            iget-object v0, p0, ${itemViewField.definingClass}->${itemViewField.name}:Landroid/view/View;
            invoke-static { v0, p1 }, $EPHEMERAL->onRowBound(Landroid/view/View;Ljava/lang/Object;)V
            :done
            return-void
        """,
        AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
    )

    // Hook right after every `definition.bind(holder, model)` call inside IgRecyclerViewAdapter.
    adapterClass.methods.forEach { method ->
        val body = method.implementation?.instructions?.toList() ?: return@forEach
        val bindCalls = body.withIndex().filter { (_, insn) ->
            (insn.opcode == Opcode.INVOKE_VIRTUAL || insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                methodRef(insn.refOrNull())?.let {
                    it.definingClass == defType && it.name == bindRow.name && it.paramTypes == bindRow.params
                } == true
        }.reversed()
        for ((index, insn) in bindCalls) {
            val holderReg = insn.invokeArgRegisterOrNull(1) ?: continue
            val modelReg = insn.invokeArgRegisterOrNull(2) ?: continue
            if (holderReg <= 15 && modelReg <= 15) {
                method.addInstructions(
                    index + 1,
                    "invoke-static { v$holderReg, v$modelReg }, $adapterType->feurstagramOnRowBound(Ljava/lang/Object;Ljava/lang/Object;)V",
                )
            }
        }
    }
}
