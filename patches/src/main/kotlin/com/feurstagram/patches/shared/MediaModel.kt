package com.feurstagram.patches.shared

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.feurstagram.patches.quoicouview.addBridge
import com.feurstagram.patches.quoicouview.params

/**
 * Shared anchors into Instagram's Media model across releases (including
 * Instagram 458+, which obfuscated `com/instagram/feed/media/Media` to `LX/...`).
 *
 * Every helper of Instagram's media codec reports its errors under these two
 * strings and returns the concrete Media type.
 */
internal object MediaModelFingerprint : Fingerprint(
    strings = listOf("Media:null_pointer_exception", "Media:array_out_of_bounds_exception"),
    custom = { method, _ ->
        method.returnType.startsWith("L") && !method.returnType.startsWith("Ljava/")
    },
)

/**
 * The media model's JSON writer: it reads each field of the backing data struct
 * right before writing it under its stable wire-format JSON key.
 */
internal object MediaJsonWriterFingerprint : Fingerprint(
    returnType = "V",
    strings = listOf("story_comments", "product_suggestions"),
    custom = { method, _ ->
        method.parameterTypes.size == 3 && method.parameterTypes[2].toString() == "I"
    },
)

internal fun Instruction.refOrNull() = (this as? ReferenceInstruction)?.reference

internal fun BytecodePatchContext.matchedClassOrNull(fingerprint: Fingerprint): ClassDef? =
    fingerprint.methodOrNull?.definingClass?.let { classDefByOrNull(it) }

internal fun BytecodePatchContext.mediaClassType(): String =
    MediaModelFingerprint.method.returnType

/** Resolves Instagram's `User` class (obfuscated to `LX/...` in 458+). */
internal fun BytecodePatchContext.userClassType(): String =
    mediaFieldWrittenAsOrNull("user")?.type ?: "Lcom/instagram/user/model/User;"

/**
 * Finds the `FieldReference` read via `IGET_OBJECT` adjacent to [jsonKey] in
 * any sibling `(writer, mediaStruct, I)V` method on [MediaJsonWriterFingerprint]'s
 * class (Instagram 458 splits the Media JSON writer across `A06`..`A0A`).
 */
internal fun BytecodePatchContext.mediaFieldWrittenAsOrNull(
    jsonKey: String,
    expectedType: String? = null,
    lookback: Int = 6,
): FieldReference? {
    val anchor = MediaJsonWriterFingerprint.methodOrNull ?: return null
    val writerClass = classDefByOrNull(anchor.definingClass) ?: return null
    val structType = anchor.parameterTypes.getOrNull(1)?.toString()
    val writers = writerClass.methods.filter { m ->
        m.returnType == "V" && m.parameterTypes.size == 3 &&
            m.parameterTypes[2].toString() == "I" &&
            (structType == null || m.parameterTypes[1].toString() == structType)
    }
    for (writer in writers) {
        val code = writer.implementation?.instructions?.toList() ?: continue
        val at = code.indexOfFirst { (it.refOrNull() as? StringReference)?.string == jsonKey }
        if (at < 0) continue
        val before = (at - 1 downTo maxOf(0, at - lookback)).firstNotNullOfOrNull { i ->
            if (code[i].opcode != Opcode.IGET_OBJECT) return@firstNotNullOfOrNull null
            (code[i].refOrNull() as? FieldReference)?.takeIf { f ->
                (structType == null || f.definingClass == structType) &&
                    (expectedType == null || f.type == expectedType)
            }
        }
        if (before != null) return before
        val after = (at + 1..minOf(code.lastIndex, at + 2)).firstNotNullOfOrNull { i ->
            if (code[i].opcode != Opcode.IGET_OBJECT) return@firstNotNullOfOrNull null
            (code[i].refOrNull() as? FieldReference)?.takeIf { f ->
                (structType == null || f.definingClass == structType) &&
                    (expectedType == null || f.type == expectedType)
            }
        }
        if (after != null) return after
    }
    return null
}

/**
 * Finds a field on `Media` that holds an instance of [holderType], when the
 * JSON writer writes from an inner struct instead of `Media` directly.
 */
internal fun BytecodePatchContext.mediaHolderFieldOrNull(
    mediaType: String,
    holderType: String,
): FieldReference? {
    if (mediaType == holderType) return null
    val mediaClass = runCatching { classDefBy(mediaType) }.getOrNull() ?: return null
    val direct = mediaClass.fields.singleOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == holderType
    }
    if (direct != null) return direct
    return mediaClass.fields.firstOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == holderType
    }
}

/**
 * Finds a public/non-static no-arg getter on [mediaType] that reads [field]
 * (preferring getters over raw field reads so Pando/TreeJNI lazy fields hydrate).
 */
internal fun BytecodePatchContext.mediaGetterForFieldOrNull(
    mediaType: String,
    field: FieldReference,
): Method? {
    val mediaClass = runCatching { classDefBy(mediaType) }.getOrNull() ?: return null
    return mediaClass.methods.firstOrNull { method ->
        !AccessFlags.STATIC.isSet(method.accessFlags) &&
            method.parameterTypes.isEmpty() &&
            method.returnType == field.type &&
            method.implementation?.instructions?.any { insn ->
                insn.opcode == Opcode.IGET_OBJECT &&
                    (insn.refOrNull() as? FieldReference)?.let {
                        it.definingClass == field.definingClass && it.name == field.name
                    } == true
            } == true
    }
}

/**
 * Finds a no-arg getter on [mediaType] anchored by [jsonKey] string literal
 * (legacy / Pando dict getter fallback).
 */
internal fun BytecodePatchContext.mediaGetterByKeyOrNull(
    mediaType: String,
    jsonKey: String,
    returnType: String,
): Method? {
    val mediaClass = runCatching { classDefBy(mediaType) }.getOrNull() ?: return null
    return mediaClass.methods.firstOrNull { method ->
        !AccessFlags.STATIC.isSet(method.accessFlags) &&
            method.parameterTypes.isEmpty() &&
            method.returnType == returnType &&
            method.implementation?.instructions?.any { insn ->
                (insn.refOrNull() as? StringReference)?.string == jsonKey
            } == true
    }
}

/**
 * Replaces an existing static stub method [name] in an extension class with a
 * direct Smali bridge preserving its access flags, parameter list, and return type.
 */
internal fun MutableClass.replaceStaticStub(
    name: String,
    registers: Int,
    smali: String,
) {
    val stub = methods.singleOrNull { it.name == name }
        ?: throw PatchException("Extension class $type has no stub method $name")
    val parameters = stub.params
    val returnType = stub.returnType
    val flags = stub.accessFlags
    methods.remove(stub)
    addBridge(name, parameters, returnType, registers, smali, flags)
}

/**
 * Emits Smali body for a static `(Object media) -> <returnType>` bridge that
 * reads a field from `Media` using its getter when present (hydrating Pando
 * models), or falls back to reading the field directly (via the inner struct
 * if `Media` wraps it). Returns null if neither a getter nor field exists.
 */
internal fun BytecodePatchContext.mediaAccessorSmaliOrNull(
    mediaType: String,
    jsonKey: String,
    expectedType: String? = null,
    castReturnType: String? = null,
): String? {
    val field = mediaFieldWrittenAsOrNull(jsonKey, expectedType)
    val getter = field?.let { mediaGetterForFieldOrNull(mediaType, it) }
        ?: expectedType?.let { mediaGetterByKeyOrNull(mediaType, jsonKey, it) }

    if (getter != null) {
        val cast = if (castReturnType != null && getter.returnType != castReturnType) {
            "check-cast v0, $castReturnType\n"
        } else ""
        return """
            if-eqz p0, :none
            check-cast p0, $mediaType
            invoke-virtual { p0 }, $mediaType->${getter.name}()${getter.returnType}
            move-result-object v0
            ${cast}return-object v0
            :none
            const/4 v0, 0x0
            return-object v0
        """.trimIndent()
    }

    if (field != null) {
        val cast = if (castReturnType != null && field.type != castReturnType) {
            "check-cast v0, $castReturnType\n"
        } else ""
        if (field.definingClass == mediaType) {
            return """
                if-eqz p0, :none
                check-cast p0, $mediaType
                iget-object v0, p0, ${field.definingClass}->${field.name}:${field.type}
                ${cast}return-object v0
                :none
                const/4 v0, 0x0
                return-object v0
            """.trimIndent()
        }
        val holderField = mediaHolderFieldOrNull(mediaType, field.definingClass)
        if (holderField != null) {
            return """
                if-eqz p0, :none
                check-cast p0, $mediaType
                iget-object v0, p0, ${holderField.definingClass}->${holderField.name}:${holderField.type}
                if-eqz v0, :none
                iget-object v0, v0, ${field.definingClass}->${field.name}:${field.type}
                ${cast}return-object v0
                :none
                const/4 v0, 0x0
                return-object v0
            """.trimIndent()
        }
    }
    return null
}

/** Computes the register index of `this` for an instance method. */
internal fun Method.thisRegisterIndex(): Int {
    if (AccessFlags.STATIC.isSet(accessFlags)) {
        throw PatchException("Static method $name has no this register")
    }
    return localRegisterCount()
}

/** Computes the register index of parameter [paramIndex] (0-based, excluding `this`). */
internal fun Method.paramRegisterIndex(paramIndex: Int): Int {
    if (paramIndex < 0) throw PatchException("Invalid negative parameter index $paramIndex in $name")
    val isStatic = AccessFlags.STATIC.isSet(accessFlags)
    val p0 = localRegisterCount()
    val before = (if (isStatic) 0 else 1) +
        parameterTypes.take(paramIndex).sumOf { p -> if (p.toString() == "J" || p.toString() == "D") 2 else 1 }
    return p0 + before
}

/** Number of local registers available below `p0` (free at instruction index 0). */
internal fun Method.localRegisterCount(): Int {
    val impl = implementation ?: return 0
    val isStatic = AccessFlags.STATIC.isSet(accessFlags)
    val paramWords = (if (isStatic) 0 else 1) +
        parameterTypes.sumOf { p -> if (p.toString() == "J" || p.toString() == "D") 2 else 1 }
    return impl.registerCount - paramWords
}

internal val MethodReference.paramTypes: List<String>
    get() = parameterTypes.map { it.toString() }

/** Returns the N-th argument register of an invoke instruction (5-reg or range), or null. */
internal fun Instruction.invokeArgRegisterOrNull(argIndex: Int): Int? = when (this) {
    is com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction -> when (argIndex) {
        0 -> registerC
        1 -> registerD
        2 -> registerE
        3 -> registerF
        4 -> registerG
        else -> null
    }
    is com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction ->
        if (argIndex in 0 until registerCount) startRegister + argIndex else null
    else -> null
}

/**
 * Finds a low register (`0..15`, not in [forbidden]) that is provably dead at
 * [atIndex] because it is unconditionally overwritten before being read on the
 * straight-line path starting at [atIndex].
 */
internal fun findDeadLowRegister(
    code: List<Instruction>,
    atIndex: Int,
    forbidden: Set<Int>,
): Int? {
    val readBeforeWrite = mutableSetOf<Int>()
    for (i in atIndex until code.size) {
        val insn = code[i]
        val op = insn.opcode
        if (op == Opcode.RETURN_VOID || op == Opcode.RETURN || op == Opcode.RETURN_OBJECT ||
            op == Opcode.RETURN_WIDE || op == Opcode.THROW || op == Opcode.GOTO ||
            op == Opcode.GOTO_16 || op == Opcode.GOTO_32 || op == Opcode.PACKED_SWITCH ||
            op == Opcode.SPARSE_SWITCH
        ) break

        // Collect registers read by this instruction.
        when (insn) {
            is com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction -> {
                val n = insn.registerCount
                if (n >= 1) readBeforeWrite += insn.registerC
                if (n >= 2) readBeforeWrite += insn.registerD
                if (n >= 3) readBeforeWrite += insn.registerE
                if (n >= 4) readBeforeWrite += insn.registerF
                if (n >= 5) readBeforeWrite += insn.registerG
            }
            is com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction -> {
                for (r in insn.startRegister until insn.startRegister + insn.registerCount) {
                    readBeforeWrite += r
                }
            }
            is com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction -> {
                if (!op.setsRegister()) readBeforeWrite += insn.registerA
                readBeforeWrite += insn.registerB
                readBeforeWrite += insn.registerC
            }
            is com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction -> {
                if (!op.setsRegister() || op.name.endsWith("_2ADDR")) readBeforeWrite += insn.registerA
                readBeforeWrite += insn.registerB
            }
            is com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction -> {
                if (!op.setsRegister()) readBeforeWrite += insn.registerA
            }
        }

        // If this instruction unconditionally writes a register not yet read, it is dead at atIndex.
        if (op.setsRegister() && !op.setsWideRegister() &&
            insn is com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
        ) {
            val dst = insn.registerA
            if (dst in 0..15 && dst !in forbidden && dst !in readBeforeWrite) {
                return dst
            }
        }

        // Stop at conditional branches since the alternate target might read registers.
        if (op.name.startsWith("IF_")) break
    }
    return null
}

/** Finds a no-arg interface/virtual getter method called right before/after [jsonKey] in a map serializer. */
internal fun Method.getterAdjacentToKeyOrNull(
    jsonKey: String,
    definingClass: String? = null,
    returnType: String? = null,
    window: Int = 5,
): MethodReference? {
    val code = implementation?.instructions?.toList() ?: return null
    val at = code.indexOfFirst { (it.refOrNull() as? StringReference)?.string == jsonKey }
    if (at < 0) return null
    // Check immediately after first (common in Kotlin map builders), then immediately before.
    val indices = ((at + 1)..minOf(code.lastIndex, at + window)) +
        ((at - 1) downTo maxOf(0, at - window))
    return indices.firstNotNullOfOrNull { i ->
        val op = code[i].opcode
        if (op != Opcode.INVOKE_INTERFACE && op != Opcode.INVOKE_INTERFACE_RANGE &&
            op != Opcode.INVOKE_VIRTUAL && op != Opcode.INVOKE_VIRTUAL_RANGE
        ) return@firstNotNullOfOrNull null
        (code[i].refOrNull() as? MethodReference)?.takeIf { ref ->
            ref.parameterTypes.isEmpty() &&
                (definingClass == null || ref.definingClass == definingClass) &&
                (returnType == null || ref.returnType == returnType)
        }
    }
}
