package com.feurstagram.patches.download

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
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.feurstagram.patches.quoicouview.addBridge
import com.feurstagram.patches.quoicouview.methodRef
import com.feurstagram.patches.quoicouview.params
import com.feurstagram.patches.shared.Constants.COMPATIBILITY_INSTAGRAM
import com.feurstagram.patches.shared.Constants.EXTENSION
import com.feurstagram.patches.shared.getterAdjacentToKeyOrNull
import com.feurstagram.patches.shared.invokeArgRegisterOrNull
import com.feurstagram.patches.shared.localRegisterCount
import com.feurstagram.patches.shared.matchedClassOrNull
import com.feurstagram.patches.shared.mediaAccessorSmaliOrNull
import com.feurstagram.patches.shared.mediaClassType
import com.feurstagram.patches.shared.paramRegisterIndex
import com.feurstagram.patches.shared.paramTypes
import com.feurstagram.patches.shared.refOrNull
import com.feurstagram.patches.shared.replaceStaticStub
import com.feurstagram.patches.shared.thisRegisterIndex
import com.feurstagram.patches.shared.userClassType
import com.feurstagram.patches.ui.FeedUfiStateToStringFingerprint

private const val EXTRACTOR = "Lcom/feurstagram/extension/MediaExtractor;"
private const val UI = "Lcom/feurstagram/extension/MediaDownloadUi;"
private const val USER_SESSION = "Lcom/instagram/common/session/UserSession;"
private const val IMAGE_INFO = "Lcom/instagram/model/mediasize/ImageInfo;"
private const val EXTENDED_IMAGE_URL = "Lcom/instagram/model/mediasize/ExtendedImageUrl;"
private const val REEL_ITEM = "Lcom/instagram/model/reels/ReelItem;"
private const val FRAGMENT_ACTIVITY = "Landroidx/fragment/app/FragmentActivity;"
private const val MEDIA_OPTION = "Lcom/instagram/feed/media/mediaoption/MediaOption\$Option;"
private const val VISUAL_VIEWER = "Linstagram/features/direct/visual/internal/DirectVisualMessageViewerController;"

// --- Media metadata & URL extraction fingerprints -----------------------------

private object ImageInfoCandidatesMapperFingerprint : Fingerprint(
    parameters = listOf(IMAGE_INFO),
    returnType = "Ljava/util/Map;",
    strings = listOf("additional_candidates", "candidates"),
)

private object VideoVersionMapperFingerprint : Fingerprint(
    returnType = "Ljava/util/Map;",
    strings = listOf("fallback", "url_expiration_timestamp_us", "height", "width", "url"),
    custom = { method, _ ->
        method.parameterTypes.size == 1 &&
            method.parameterTypes[0].toString().endsWith("/VideoVersionIntf;")
    },
)

private object AudioIntfMapperFingerprint : Fingerprint(
    returnType = "Ljava/util/Map;",
    strings = listOf("audio_src", "audio_src_expiration_timestamp_us", "codec", "duration"),
)

// --- Direct messages (Save menu, MediaSaver, Voice notes, View-Once viewer) ---

private object DmLongPressMenuFingerprint : Fingerprint(
    returnType = "V",
    strings = listOf("⏰", "userSession"),
)

private object DirectThreadMediaSaverModuleFingerprint : Fingerprint(
    name = "getModuleName",
    returnType = "Ljava/lang/String;",
    strings = listOf("DirectThreadMediaSaver"),
)

private object VoiceMessageAudioFieldFingerprint : Fingerprint(
    strings = listOf("prepare audio source link"),
)

// --- Stories, Posts & Reels surface fingerprints ------------------------------

private object StoryToolbarBinderFingerprint : Fingerprint(
    returnType = "V",
    strings = listOf("ReelViewerItemToolbarBinder.bindView"),
    custom = { method, _ -> AccessFlags.STATIC.isSet(method.accessFlags) },
)

private object FeedUfiRendererSelectorFingerprint : Fingerprint(
    returnType = "Ljava/lang/Integer;",
    strings = listOf("litho", "view"),
)

private object FeedUfiModuleGateFingerprint : Fingerprint(
    returnType = "Ljava/lang/Integer;",
    strings = listOf("feed_timeline"),
    custom = { method, _ ->
        !AccessFlags.STATIC.isSet(method.accessFlags) &&
            method.parameterTypes.size == 2 &&
            method.params[1] == "Ljava/lang/String;"
    },
)

private object ClipsItemStateToStringFingerprint : Fingerprint(
    name = "toString",
    returnType = "Ljava/lang/String;",
    strings = listOf("ClipsItemState(lastUserPausedPositionMs="),
)

private object EditMediaInfoCarouselIndexFingerprint : Fingerprint(
    definingClass = "Linstagram/features/creation/fragment/EditMediaInfoFragment;",
    returnType = "Ljava/lang/String;",
    strings = listOf("carousel"),
)

private object ReelOverflowControllerFingerprint : Fingerprint(
    strings = listOf("ClipsOrganicMediaItemViewMoreOptionsController", "reels"),
)

private object PostOverflowEnumClinitFingerprint : Fingerprint(
    definingClass = MEDIA_OPTION,
    name = "<clinit>",
)

private object PostOverflowButtonTypeFingerprint : Fingerprint(
    strings = listOf("UNSET_OR_UNRECOGNIZED_ENUM_VALUE", "ACTION", "DESTRUCTIVE"),
)

private object PostOverflowCreatorFingerprint : Fingerprint(
    returnType = "V",
    strings = listOf("MediaOptionsOverflowMenuCreator"),
)

private object PostOverflowListBuilderFingerprint : Fingerprint(
    strings = listOf("TEXT_POST_APP_INACTIVE"),
)

private object PostOverflowClickFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf(MEDIA_OPTION),
    strings = listOf("MediaOptionsOverflowHelper"),
)

private object PostOverflowWhitelistFingerprint : Fingerprint(
    returnType = "Ljava/util/List;",
    parameters = listOf("Z"),
    custom = { method, _ ->
        val insns = if (AccessFlags.STATIC.isSet(method.accessFlags)) method.implementation?.instructions else null
        if (insns == null) {
            false
        } else {
            var hasWhy = false
            var hasReport = false
            for (insn in insns) {
                val f = insn.refOrNull() as? FieldReference ?: continue
                if (f.definingClass != MEDIA_OPTION) continue
                if (f.name == "WHY_AM_I_SEEING_THIS") hasWhy = true
                if (f.name == "REPORT") hasReport = true
            }
            hasWhy && hasReport
        }
    },
)

@Suppress("unused")
val mediaDownloadPatch = bytecodePatch(
    name = "Media download",
    description = "Adds 1-tap full-quality media downloads across DMs (photos, videos, voice notes " +
        "and view-once), Stories, Posts/Carousels and Reels, compatible with Instagram 458+.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_INSTAGRAM)

    extendWith(EXTENSION)

    execute {
        val mediaType = mediaClassType()
        val userType = userClassType()
        wireMediaExtractor(mediaType, userType)
        val carouselField = resolveCarouselIndexFieldOrNull()
        wireCarouselIndexBridge(carouselField)
        hookDirectMessages(mediaType, userType)
        hookStories(mediaType)
        hookPosts(mediaType, carouselField)
        hookReels(mediaType, carouselField)
    }
}

// --- 1. MediaExtractor bridges ------------------------------------------------

private fun BytecodePatchContext.wireMediaExtractor(mediaType: String, userType: String) {
    val extractor = mutableClassDefBy(EXTRACTOR)

    extractor.replaceStaticStub(
        "isMedia", 2,
        """
            instance-of v0, p0, $mediaType
            return v0
        """,
    )

    val imageInfoSmali = mediaAccessorSmaliOrNull(mediaType, "image_versions2", IMAGE_INFO)
        ?: throw PatchException("Could not resolve image_versions2 on $mediaType")
    extractor.replaceStaticStub("rawImageInfo", 2, imageInfoSmali)

    val videoVersionsSmali = mediaAccessorSmaliOrNull(mediaType, "video_versions", "Ljava/util/List;")
        ?: throw PatchException("Could not resolve video_versions on $mediaType")
    extractor.replaceStaticStub("rawVideoVersions", 2, videoVersionsSmali)

    mediaAccessorSmaliOrNull(mediaType, "carousel_media", "Ljava/util/List;")?.let {
        extractor.replaceStaticStub("rawCarousel", 2, it)
    }
    mediaAccessorSmaliOrNull(mediaType, "video_dash_manifest", "Ljava/lang/String;")?.let {
        extractor.replaceStaticStub("rawDashManifest", 2, it)
    }
    mediaAccessorSmaliOrNull(mediaType, "has_audio", "Ljava/lang/Boolean;")?.let {
        extractor.replaceStaticStub("rawHasAudio", 2, it)
    }
    (mediaAccessorSmaliOrNull(mediaType, "id", "Ljava/lang/String;")
        ?: mediaAccessorSmaliOrNull(mediaType, "pk", "Ljava/lang/String;"))?.let {
        extractor.replaceStaticStub("rawMediaId", 2, it)
    }
    mediaAccessorSmaliOrNull(mediaType, "user", userType)?.let {
        extractor.replaceStaticStub("rawUser", 2, it)
    }

    // ImageInfo -> candidates List<ExtendedImageUrl>
    // In Kotlin map builders, `imageInfo.candidates()` is called before the loop that maps
    // each ExtendedImageUrl and puts the result under the "candidates" key.
    val candidatesMapper = ImageInfoCandidatesMapperFingerprint.method
    val candidatesCode = candidatesMapper.instructions.toList()
    val candidatesKeyIdx = candidatesCode.indexOfFirst { (it.refOrNull() as? StringReference)?.string == "candidates" }
    val candidatesGetter = if (candidatesKeyIdx >= 0) {
        (candidatesKeyIdx - 1 downTo 0).firstNotNullOfOrNull { i ->
            val op = candidatesCode[i].opcode
            if (op != Opcode.INVOKE_INTERFACE && op != Opcode.INVOKE_INTERFACE_RANGE) return@firstNotNullOfOrNull null
            (candidatesCode[i].refOrNull() as? MethodReference)?.takeIf { ref ->
                ref.definingClass == IMAGE_INFO && ref.parameterTypes.isEmpty() && ref.returnType == "Ljava/util/List;"
            }
        }
    } else null ?: candidatesMapper.getterAdjacentToKeyOrNull("candidates", IMAGE_INFO, "Ljava/util/List;")
    val resolvedCandidatesGetter = candidatesGetter
        ?: throw PatchException("Could not resolve ImageInfo.candidates getter")
    extractor.replaceStaticStub(
        "imageCandidates", 2,
        """
            if-eqz p0, :none
            check-cast p0, $IMAGE_INFO
            invoke-interface { p0 }, $IMAGE_INFO->${resolvedCandidatesGetter.name}()Ljava/util/List;
            move-result-object v0
            return-object v0
            :none
            const/4 v0, 0x0
            return-object v0
        """,
    )

    // ExtendedImageUrl -> getUrl / getWidth / getHeight (unobfuscated model API).
    extractor.replaceStaticStub(
        "imageUrl", 2,
        """
            if-eqz p0, :none
            check-cast p0, $EXTENDED_IMAGE_URL
            invoke-virtual { p0 }, $EXTENDED_IMAGE_URL->getUrl()Ljava/lang/String;
            move-result-object v0
            return-object v0
            :none
            const/4 v0, 0x0
            return-object v0
        """,
    )
    extractor.replaceStaticStub(
        "imageWidth", 2,
        """
            if-eqz p0, :zero
            check-cast p0, $EXTENDED_IMAGE_URL
            invoke-virtual { p0 }, $EXTENDED_IMAGE_URL->getWidth()I
            move-result v0
            return v0
            :zero
            const/4 v0, 0x0
            return v0
        """,
    )
    extractor.replaceStaticStub(
        "imageHeight", 2,
        """
            if-eqz p0, :zero
            check-cast p0, $EXTENDED_IMAGE_URL
            invoke-virtual { p0 }, $EXTENDED_IMAGE_URL->getHeight()I
            move-result v0
            return v0
            :zero
            const/4 v0, 0x0
            return v0
        """,
    )

    // VideoVersionIntf -> url, width, height
    val videoMapper = VideoVersionMapperFingerprint.method
    val videoIntf = videoMapper.params.single()
    val videoUrlGetter = videoMapper.getterAdjacentToKeyOrNull("url", videoIntf, "Ljava/lang/String;")
        ?: throw PatchException("Could not resolve VideoVersionIntf.url getter")
    val videoWidthGetter = videoMapper.getterAdjacentToKeyOrNull("width", videoIntf)
        ?: throw PatchException("Could not resolve VideoVersionIntf.width getter")
    val videoHeightGetter = videoMapper.getterAdjacentToKeyOrNull("height", videoIntf)
        ?: throw PatchException("Could not resolve VideoVersionIntf.height getter")

    extractor.replaceStaticStub(
        "videoUrl", 2,
        """
            if-eqz p0, :none
            check-cast p0, $videoIntf
            invoke-interface { p0 }, $videoIntf->${videoUrlGetter.name}()Ljava/lang/String;
            move-result-object v0
            return-object v0
            :none
            const/4 v0, 0x0
            return-object v0
        """,
    )
    extractor.replaceStaticStub("videoWidth", 2, intOrBoxedInterfaceGetterSmali(videoIntf, videoWidthGetter))
    extractor.replaceStaticStub("videoHeight", 2, intOrBoxedInterfaceGetterSmali(videoIntf, videoHeightGetter))

    // Audio interface (voice notes): audio_src
    AudioIntfMapperFingerprint.methodOrNull?.let { audioMapper ->
        val audioSrcGetter = audioMapper.getterAdjacentToKeyOrNull("audio_src", returnType = "Ljava/lang/String;")
        if (audioSrcGetter != null) {
            val audioIntf = audioSrcGetter.definingClass
            extractor.replaceStaticStub(
                "audioUrl", 2,
                """
                    if-eqz p0, :none
                    check-cast p0, $audioIntf
                    invoke-interface { p0 }, $audioIntf->${audioSrcGetter.name}()Ljava/lang/String;
                    move-result-object v0
                    return-object v0
                    :none
                    const/4 v0, 0x0
                    return-object v0
                """,
            )
            val audioOnMedia = mediaAccessorSmaliOrNull(mediaType, "audio", audioIntf)
                ?: mediaAccessorSmaliOrNull(mediaType, "audio")
                ?: classDefBy(mediaType).methods.firstOrNull {
                    !AccessFlags.STATIC.isSet(it.accessFlags) && it.parameterTypes.isEmpty() && it.returnType == audioIntf
                }?.let { m ->
                    """
                        if-eqz p0, :none
                        check-cast p0, $mediaType
                        invoke-virtual { p0 }, $mediaType->${m.name}()$audioIntf
                        move-result-object v0
                        return-object v0
                        :none
                        const/4 v0, 0x0
                        return-object v0
                    """.trimIndent()
                }
            if (audioOnMedia != null) {
                extractor.replaceStaticStub("rawAudio", 2, audioOnMedia)
            }
        }
    }

    // User -> username & userId (handles both unobfuscated User and 458's obfuscated LX/... User)
    val userClass = classDefByOrNull(userType)
    val userIdMethod = userClass?.methods?.firstOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.parameterTypes.isEmpty() &&
            it.returnType == "Ljava/lang/String;" && it.name == "getId"
    } ?: userClass?.methods?.firstOrNull { it.name == "toString" && it.parameterTypes.isEmpty() }
        ?.implementation?.instructions?.firstNotNullOfOrNull { insn ->
            methodRef(insn.refOrNull())?.takeIf { ref ->
                ref.definingClass == userType && ref.parameterTypes.isEmpty() &&
                    ref.returnType == "Ljava/lang/String;" && ref.name != "toString"
            }
        }?.let { ref ->
            userClass.methods.firstOrNull { it.name == ref.name && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;" }
        }
    if (userIdMethod != null) {
        extractor.replaceStaticStub(
            "userIdOf", 2,
            """
                if-eqz p0, :none
                check-cast p0, $userType
                invoke-virtual { p0 }, $userType->${userIdMethod.name}()Ljava/lang/String;
                move-result-object v0
                return-object v0
                :none
                const/4 v0, 0x0
                return-object v0
            """,
        )
    }

    val usernameMethod = userClass?.methods?.firstOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.parameterTypes.isEmpty() &&
            it.returnType == "Ljava/lang/String;" && it.name == "getUsername"
    } ?: userClass?.methods?.firstOrNull { m ->
        !AccessFlags.STATIC.isSet(m.accessFlags) && m.parameterTypes.isEmpty() &&
            m.returnType == "Ljava/lang/String;" &&
            m.name != userIdMethod?.name && m.name != "toString" && m.name != "getTypeName" &&
            !m.name.startsWith("Cc") &&
            m.implementation?.instructions?.none { insn ->
                methodRef(insn.refOrNull())?.definingClass == "Landroid/os/Looper;"
            } == true &&
            m.implementation?.instructions?.any { insn ->
                val helper = methodRef(insn.refOrNull())?.takeIf {
                    it.returnType == "Ljava/lang/String;" && it.parameterTypes.size == 1
                } ?: return@any false
                val helperClass = classDefByOrNull(helper.definingClass) ?: return@any false
                val helperMethod = helperClass.methods.firstOrNull { it.name == helper.name } ?: return@any false
                val helperInsns = helperMethod.implementation?.instructions?.toList().orEmpty()
                helperInsns.any {
                    methodRef(it.refOrNull())?.returnType == "Ljava/lang/String;" &&
                        methodRef(it.refOrNull())?.paramTypes == listOf("I")
                } && helperInsns.none { (it.refOrNull() as? StringReference)?.string == " " }
            } == true
    }
    if (usernameMethod != null) {
        extractor.replaceStaticStub(
            "usernameOf", 2,
            """
                if-eqz p0, :none
                check-cast p0, $userType
                invoke-virtual { p0 }, $userType->${usernameMethod.name}()Ljava/lang/String;
                move-result-object v0
                return-object v0
                :none
                const/4 v0, 0x0
                return-object v0
            """,
        )
    }
}

private fun intOrBoxedInterfaceGetterSmali(intfType: String, getter: MethodReference): String =
    if (getter.returnType == "I") {
        """
            if-eqz p0, :zero
            check-cast p0, $intfType
            invoke-interface { p0 }, $intfType->${getter.name}()I
            move-result v0
            return v0
            :zero
            const/4 v0, 0x0
            return v0
        """.trimIndent()
    } else {
        """
            if-eqz p0, :zero
            check-cast p0, $intfType
            invoke-interface { p0 }, $intfType->${getter.name}()Ljava/lang/Integer;
            move-result-object v0
            if-eqz v0, :zero
            invoke-virtual { v0 }, Ljava/lang/Integer;->intValue()I
            move-result v0
            return v0
            :zero
            const/4 v0, 0x0
            return v0
        """.trimIndent()
    }

// --- Carousel slide index resolution -----------------------------------------

private fun BytecodePatchContext.resolveCarouselIndexFieldOrNull(): FieldReference? {
    // Prefer shared MediaState type between FeedUfiState and ClipsItemState.
    val ufiFields = matchedClassOrNull(FeedUfiStateToStringFingerprint)?.fields?.map { it.type }?.toSet().orEmpty()
    val clipsFields = matchedClassOrNull(ClipsItemStateToStringFingerprint)?.fields?.map { it.type }?.toSet().orEmpty()
    val shared = (ufiFields intersect clipsFields).filter { t ->
        t.startsWith("LX/") || t.startsWith("Lcom/instagram/feed/")
    }
    for (candidateType in shared) {
        val cls = runCatching { classDefBy(candidateType) }.getOrNull() ?: continue
        // Look for an `int` field read by a `getPosition()I` getter or EditMediaInfoFragment.
        val posGetter = cls.methods.firstOrNull {
            !AccessFlags.STATIC.isSet(it.accessFlags) && it.parameterTypes.isEmpty() &&
                it.returnType == "I" && it.name == "getPosition"
        }
        val fromGetter = posGetter?.implementation?.instructions?.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.IGET) (insn.refOrNull() as? FieldReference)?.takeIf { it.type == "I" }
            else null
        }
        if (fromGetter != null) return fromGetter
    }
    // Fallback: EditMediaInfoFragment reads the carousel index `int` field on MediaState.
    val edit = EditMediaInfoCarouselIndexFingerprint.methodOrNull ?: return null
    return edit.implementation?.instructions?.firstNotNullOfOrNull { insn ->
        if (insn.opcode == Opcode.IGET) {
            (insn.refOrNull() as? FieldReference)?.takeIf {
                it.type == "I" && (shared.isEmpty() || it.definingClass in shared)
            }
        } else null
    }
}

private fun BytecodePatchContext.wireCarouselIndexBridge(carouselField: FieldReference?) {
    if (carouselField == null) return
    val ufiClass = matchedClassOrNull(FeedUfiStateToStringFingerprint) ?: return
    val stateField = ufiClass.fields.firstOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == carouselField.definingClass
    } ?: return
    mutableClassDefBy(UI).replaceStaticStub(
        "carouselIndexFromUfiState", 2,
        """
            if-eqz p0, :zero
            check-cast p0, ${ufiClass.type}
            iget-object v0, p0, ${stateField.definingClass}->${stateField.name}:${stateField.type}
            if-eqz v0, :zero
            iget v0, v0, ${carouselField.definingClass}->${carouselField.name}:I
            return v0
            :zero
            const/4 v0, 0x0
            return v0
        """,
    )
}

// --- 2. Direct Messages (Long-press Save, Voice Notes, View-Once Viewer) -----

private fun BytecodePatchContext.hookDirectMessages(mediaType: String, userType: String) {
    // 2a. Expose native "Save" in DM long-press context menu when Downloads is enabled.
    DmLongPressMenuFingerprint.method.apply {
        val code = instructions.toList()
        val gateIdx = (0 until code.size - 2).firstOrNull { i ->
            code[i].opcode == Opcode.IF_EQZ &&
                code[i + 1].opcode == Opcode.IF_NEZ &&
                code[i + 2].opcode == Opcode.SGET_OBJECT
        } ?: throw PatchException("DM long-press save gate shape changed")
        val reg = (code[gateIdx] as OneRegisterInstruction).registerA
        addInstructionsWithLabels(
            gateIdx,
            """
                if-nez v$reg, :feur_dm_save_gate
                invoke-static { }, $UI->isEnabled()Z
                move-result v$reg
            """,
            ExternalLabel("feur_dm_save_gate", getInstruction(gateIdx)),
        )
    }

    // 2b. Intercept DirectThreadMediaSaver for voice notes and high-res DM media.
    val saverClass = DirectThreadMediaSaverModuleFingerprint.classDef
    val activityField = saverClass.fields.singleOrNull {
        it.type == "Landroid/app/Activity;" && !AccessFlags.STATIC.isSet(it.accessFlags)
    } ?: throw PatchException("DirectThreadMediaSaver has no single Activity field")

    val saveMethod = mutableClassDefBy(saverClass.type).methods.firstOrNull { method ->
        AccessFlags.STATIC.isSet(method.accessFlags) &&
            method.returnType == "V" &&
            method.parameterTypes.size == 5 &&
            method.params.last() == "Z" &&
            method.implementation?.instructions?.any { insn ->
                (insn.refOrNull() as? StringReference)?.string == "android.permission.WRITE_EXTERNAL_STORAGE" ||
                    (insn.refOrNull() as? FieldReference)?.let {
                        it.definingClass == "Landroid/os/Build\$VERSION;" && it.name == "SDK_INT"
                    } == true
            } == true
    } ?: throw PatchException("DirectThreadMediaSaver save method not found")

    if (saveMethod.localRegisterCount() < 2) {
        throw PatchException("DirectThreadMediaSaver save method has fewer than 2 local registers")
    }
    val saverParam = saveMethod.paramRegisterIndex(1)
    val msgParam = saveMethod.paramRegisterIndex(2)
    saveMethod.addInstructionsWithLabels(
        0,
        """
            move-object/from16 v0, v$saverParam
            iget-object v0, v0, ${activityField.definingClass}->${activityField.name}:Landroid/app/Activity;
            move-object/from16 v1, v$msgParam
            invoke-static { v0, v1 }, $UI->onDirectSave(Landroid/content/Context;Ljava/lang/Object;)Z
            move-result v1
            if-eqz v1, :native_save
            return-void
        """,
        ExternalLabel("native_save", saveMethod.getInstruction(0)),
    )

    // Wire voice-note extraction from MessageInfo (or DirectItem) -> voice wrapper -> Media.
    VoiceMessageAudioFieldFingerprint.methodOrNull?.let { audioMethod ->
        val code = audioMethod.implementation?.instructions?.toList().orEmpty()
        val at = code.indexOfFirst { (it.refOrNull() as? StringReference)?.string == "prepare audio source link" }
        val voiceField = if (at >= 0) {
            code.drop(at + 1).firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.IGET_OBJECT) insn.refOrNull() as? FieldReference else null
            }
        } else null
        val mediaInVoice = voiceField?.let { vf ->
            classDefByOrNull(vf.type)?.fields?.firstOrNull {
                !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == mediaType
            }
        }
        if (voiceField != null && mediaInVoice != null) {
            val msgWrapperType = saveMethod.params[2]
            val unwrapField = if (msgWrapperType != voiceField.definingClass) {
                classDefByOrNull(msgWrapperType)?.fields?.firstOrNull {
                    !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == voiceField.definingClass
                }
            } else null
            val unwrapSmali = if (unwrapField != null) {
                """
                    instance-of v0, p0, $msgWrapperType
                    if-eqz v0, :check_direct
                    check-cast p0, $msgWrapperType
                    iget-object p0, p0, ${unwrapField.definingClass}->${unwrapField.name}:${unwrapField.type}
                    if-eqz p0, :none
                    :check_direct
                """.trimIndent()
            } else ""
            mutableClassDefBy(UI).replaceStaticStub(
                "voiceMediaFromMessage", 2,
                """
                    if-eqz p0, :none
                    $unwrapSmali
                    instance-of v0, p0, ${voiceField.definingClass}
                    if-eqz v0, :none
                    check-cast p0, ${voiceField.definingClass}
                    iget-object v0, p0, ${voiceField.definingClass}->${voiceField.name}:${voiceField.type}
                    if-eqz v0, :none
                    iget-object v0, v0, ${mediaInVoice.definingClass}->${mediaInVoice.name}:${mediaInVoice.type}
                    return-object v0
                    :none
                    const/4 v0, 0x0
                    return-object v0
                """,
            )
        }
    }

    // 2c. Full-screen view-once viewer overlay button (works even with Ghost mode off).
    val visualClass = classDefByOrNull(VISUAL_VIEWER)?.let { mutableClassDefBy(VISUAL_VIEWER) }
    val visualMethod = visualClass?.methods?.firstOrNull { m ->
        val body = m.implementation?.instructions?.toList() ?: return@firstOrNull false
        body.any { (it.refOrNull() as? StringReference)?.string == "directVisualViewerSummaryLogger" } &&
            body.any { insn ->
                (insn.opcode == Opcode.INVOKE_VIRTUAL || insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                    methodRef(insn.refOrNull())?.let { ref ->
                        ref.returnType == "Z" && ref.paramTypes == listOf(userType)
                    } == true
            }
    }
    visualMethod?.apply {
        val isStatic = AccessFlags.STATIC.isSet(accessFlags)
        if (isStatic && localRegisterCount() >= 2) {
            val ctrlIdx = params.indexOf(VISUAL_VIEWER)
            if (ctrlIdx >= 0) {
                val ctrlReg = paramRegisterIndex(ctrlIdx)
                val itemIdx = params.indices.firstOrNull { it != ctrlIdx && params[it].startsWith("L") }
                val itemMove = if (itemIdx != null) {
                    "move-object/from16 v1, v${paramRegisterIndex(itemIdx)}"
                } else {
                    "const/4 v1, 0x0"
                }
                addInstructions(
                    0,
                    """
                        move-object/from16 v0, v$ctrlReg
                        $itemMove
                        invoke-static { v0, v1 }, $UI->attachVisualViewerButton(Ljava/lang/Object;Ljava/lang/Object;)V
                    """,
                )
            }
        } else if (!isStatic && localRegisterCount() >= 2) {
            val thisReg = thisRegisterIndex()
            val itemIdx = params.indices.firstOrNull { params[it].startsWith("L") }
            val itemMove = if (itemIdx != null) {
                "move-object/from16 v1, v${paramRegisterIndex(itemIdx)}"
            } else {
                "const/4 v1, 0x0"
            }
            addInstructions(
                0,
                """
                    move-object/from16 v0, v$thisReg
                    $itemMove
                    invoke-static { v0, v1 }, $UI->attachVisualViewerButton(Ljava/lang/Object;Ljava/lang/Object;)V
                """,
            )
        }
    }
}

// --- 3. Stories & Highlights --------------------------------------------------

private fun BytecodePatchContext.hookStories(mediaType: String) {
    val binder = StoryToolbarBinderFingerprint.method
    val uiClass = mutableClassDefBy(UI)

    // ReelItem -> Media field
    val reelItemClass = classDefBy(REEL_ITEM)
    val mediaField = reelItemClass.fields.filter {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == mediaType
    }.let { fields ->
        if (fields.size == 1) fields.single()
        else {
            reelItemClass.methods.filter {
                !AccessFlags.STATIC.isSet(it.accessFlags) && it.parameterTypes.isEmpty() && it.returnType == mediaType
            }.flatMap { it.implementation?.instructions?.toList().orEmpty() }
                .filter { it.opcode == Opcode.IGET_OBJECT }
                .mapNotNull { it.refOrNull() as? FieldReference }
                .firstOrNull { it.definingClass == REEL_ITEM && it.type == mediaType }
        }
    } ?: throw PatchException("Could not resolve Media field on $REEL_ITEM")

    uiClass.replaceStaticStub(
        "storyItemMedia", 2,
        """
            if-eqz p0, :none
            check-cast p0, $REEL_ITEM
            iget-object v0, p0, ${mediaField.definingClass}->${mediaField.name}:$mediaType
            return-object v0
            :none
            const/4 v0, 0x0
            return-object v0
        """,
    )

    // Ordered items list on the Reel viewer model parameter.
    val itemsMethod = binder.params.mapNotNull { type ->
        val methods = runCatching { classDefBy(type) }.getOrNull()?.methods ?: return@mapNotNull null
        val hasIndexed = methods.any {
            !AccessFlags.STATIC.isSet(it.accessFlags) &&
                it.params == listOf(USER_SESSION, "I") && it.returnType == REEL_ITEM
        }
        if (!hasIndexed) return@mapNotNull null
        methods.firstOrNull {
            AccessFlags.PUBLIC.isSet(it.accessFlags) && !AccessFlags.STATIC.isSet(it.accessFlags) &&
                it.params == listOf(USER_SESSION) && it.returnType == "Ljava/util/List;"
        }
    }.firstOrNull()

    val reelParamIdx = itemsMethod?.let { m -> binder.params.indexOf(m.definingClass) } ?: -1
    if (itemsMethod != null) {
        uiClass.replaceStaticStub(
            "storyReelItems", 3,
            """
                if-eqz p0, :none
                if-eqz p1, :none
                check-cast p0, ${itemsMethod.definingClass}
                check-cast p1, $USER_SESSION
                invoke-virtual { p0, p1 }, ${itemsMethod.definingClass}->${itemsMethod.name}($USER_SESSION)Ljava/util/List;
                move-result-object v0
                return-object v0
                :none
                const/4 v0, 0x0
                return-object v0
            """,
        )
    }

    val reelItemIdx = binder.params.indexOf(REEL_ITEM)
    val sessionIdx = binder.params.indexOf(USER_SESSION)
    val holderIdx = binder.params.indices.firstOrNull { idx ->
        val t = binder.params[idx]
        idx != reelItemIdx && idx != sessionIdx && idx != reelParamIdx &&
            t.startsWith("L") && !t.startsWith("Ljava/") && !t.startsWith("Landroid/") &&
            runCatching { classDefBy(t) }.getOrNull()?.fields?.any {
                !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == "Landroid/view/View;"
            } == true
    } ?: throw PatchException("StoryToolbarBinder has no view-holder parameter")

    if (reelItemIdx < 0 || sessionIdx < 0 || binder.localRegisterCount() < 4) {
        throw PatchException("StoryToolbarBinder parameter/register layout changed")
    }

    val holderReg = binder.paramRegisterIndex(holderIdx)
    val itemReg = binder.paramRegisterIndex(reelItemIdx)
    val sessionReg = binder.paramRegisterIndex(sessionIdx)
    val reelMove = if (reelParamIdx >= 0) {
        "move-object/from16 v3, v${binder.paramRegisterIndex(reelParamIdx)}"
    } else {
        "const/4 v3, 0x0"
    }

    // Hook at entry (index 0): the view-holder's toolbar views are already inflated in <init>,
    // and hooking at RETURN_VOID can be bypassed by Systrace.isEnabled() IF_EQZ jumps.
    binder.addInstructions(
        0,
        """
            move-object/from16 v0, v$holderReg
            move-object/from16 v1, v$itemReg
            move-object/from16 v2, v$sessionReg
            $reelMove
            invoke-static { v0, v1, v2, v3 }, $UI->bindStoryToolbar(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V
        """,
    )
}

// --- 4. Posts & Carousels (Inline button + ⋯ Overflow Menu fallback) ---------

private fun BytecodePatchContext.hookPosts(mediaType: String, carouselField: FieldReference?) {
    // 4a. Pin main-feed UFI renderer to "view" while downloads are enabled so the inline button attaches.
    FeedUfiRendererSelectorFingerprint.methodOrNull?.let { selector ->
        val code = selector.instructions.toList()
        val viewStrIdx = code.indexOfFirst { (it.refOrNull() as? StringReference)?.string == "view" }
        val viewVariantField = if (viewStrIdx >= 0) {
            code.drop(viewStrIdx + 1).take(10).firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.SGET_OBJECT) {
                    (insn.refOrNull() as? FieldReference)?.takeIf { it.type == "Ljava/lang/Integer;" }
                } else null
            }
        } else null

        if (viewVariantField != null && selector.localRegisterCount() >= 1) {
            selector.addInstructionsWithLabels(
                0,
                """
                    invoke-static { }, $UI->isEnabled()Z
                    move-result v0
                    if-eqz v0, :original_ufi
                    sget-object v0, ${viewVariantField.definingClass}->${viewVariantField.name}:Ljava/lang/Integer;
                    return-object v0
                """,
                ExternalLabel("original_ufi", selector.getInstruction(0)),
            )
        }
    }

    // 4a-2. Allow Profile, Explore, Search and Single-Post feeds through the "feed_timeline"
    // module gate so they also render View UFI with our inline 1-tap download icon.
    FeedUfiModuleGateFingerprint.methodOrNull?.let { gate ->
        val code = gate.instructions.toList()
        val timelineIdx = code.indexOfFirst { (it.refOrNull() as? StringReference)?.string == "feed_timeline" }
        val ifEqzIdx = if (timelineIdx >= 0) {
            (timelineIdx + 1 until minOf(code.size, timelineIdx + 6)).firstOrNull { i ->
                code[i].opcode == Opcode.IF_EQZ
            }
        } else null
        if (ifEqzIdx != null) {
            val reg = (code[ifEqzIdx] as OneRegisterInstruction).registerA
            gate.addInstructionsWithLabels(
                ifEqzIdx,
                """
                    if-nez v$reg, :feur_ufi_module_ok
                    invoke-static { }, $UI->isEnabled()Z
                    move-result v$reg
                """,
                ExternalLabel("feur_ufi_module_ok", gate.getInstruction(ifEqzIdx)),
            )
        }
    }

    // 4b. Hook the Feed UFI binder taking MediaUfiUiState to place the 1-tap button beside Save.
    val ufiStateType = matchedClassOrNull(FeedUfiStateToStringFingerprint)?.type
    val mediaFieldOnState = ufiStateType?.let { t ->
        classDefBy(t).fields.singleOrNull { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == mediaType }
    }
    if (ufiStateType != null && mediaFieldOnState != null) {
        var hookedBinder = false
        classDefForEach { cls ->
            if (hookedBinder || cls.type.startsWith("Lcom/feurstagram/")) return@classDefForEach
            val bindCandidate = cls.methods.firstOrNull { m ->
                !AccessFlags.STATIC.isSet(m.accessFlags) && m.returnType == "V" &&
                    m.parameterTypes.size == 4 && m.params[2] == ufiStateType &&
                    m.params[3].startsWith("L") &&
                    classDefByOrNull(m.params[3])?.let { holderCls ->
                        holderCls.methods.any { it.name == "<init>" && it.params == listOf("Landroid/view/View;") } &&
                            holderCls.fields.any { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == "Landroid/view/View;" }
                    } == true
            } ?: return@classDefForEach

            val holderCls = classDefBy(bindCandidate.params[3])
            val rootViewField = holderCls.methods.first { it.name == "<init>" && it.params == listOf("Landroid/view/View;") }
                .implementation?.instructions?.firstNotNullOfOrNull { insn ->
                    if (insn.opcode == Opcode.IPUT_OBJECT) {
                        (insn.refOrNull() as? FieldReference)?.takeIf {
                            it.definingClass == holderCls.type && it.type == "Landroid/view/View;"
                        }
                    } else null
                } ?: return@classDefForEach

            val mutableBind = mutableClassDefBy(cls.type).methods.single {
                it.name == bindCandidate.name && it.params == bindCandidate.params
            }
            if (mutableBind.localRegisterCount() >= 3) {
                val stateReg = mutableBind.paramRegisterIndex(2)
                val holderReg = mutableBind.paramRegisterIndex(3)
                val feedHook = """
                    move-object/from16 v0, v$holderReg
                    iget-object v0, v0, ${rootViewField.definingClass}->${rootViewField.name}:Landroid/view/View;
                    move-object/from16 v2, v$stateReg
                    iget-object v1, v2, ${mediaFieldOnState.definingClass}->${mediaFieldOnState.name}:$mediaType
                    invoke-static { v0, v1, v2 }, $UI->bindFeedActionBar(Landroid/view/View;Ljava/lang/Object;Ljava/lang/Object;)V
                """.trimIndent()
                val bindReturns = mutableBind.instructions.filter { it.opcode == Opcode.RETURN_VOID }.reversed()
                if (bindReturns.isEmpty()) {
                    mutableBind.addInstructions(0, feedHook)
                } else {
                    for (ret in bindReturns) {
                        mutableBind.addInstructions(ret.location.index, feedHook)
                    }
                }
                hookedBinder = true
            }
        }
    }

    // 4c. Post ⋯ overflow menu fallback ("Download") when MediaOption$Option is present.
    hookPostOverflowMenu(mediaType, carouselField)
}

private fun BytecodePatchContext.hookPostOverflowMenu(mediaType: String, carouselField: FieldReference?) {
    val clinit = PostOverflowEnumClinitFingerprint.methodOrNull ?: return
    val buttonTypeClass = matchedClassOrNull(PostOverflowButtonTypeFingerprint) ?: return
    val creatorClass = matchedClassOrNull(PostOverflowCreatorFingerprint) ?: return
    val listMethod = PostOverflowListBuilderFingerprint.methodOrNull ?: return
    val clickMethod = PostOverflowClickFingerprint.methodOrNull ?: return

    val addOptionMethod = creatorClass.methods.firstOrNull { m ->
        AccessFlags.STATIC.isSet(m.accessFlags) && m.returnType == "V" &&
            m.params.size == 7 &&
            m.params[0] == buttonTypeClass.type &&
            m.params[1] == MEDIA_OPTION &&
            m.params[2] == creatorClass.type &&
            m.params[4] == "Ljava/lang/CharSequence;" &&
            m.params[5] == "Ljava/util/ArrayList;" &&
            m.params[6] == "Z"
    } ?: return

    val normalConst: FieldReference = buttonTypeClass.fields.firstOrNull {
        AccessFlags.STATIC.isSet(it.accessFlags) && it.type == buttonTypeClass.type && it.name == "NORMAL"
    } ?: buttonTypeClass.methods.firstOrNull { it.name == "<clinit>" }
        ?.implementation?.instructions?.toList()?.let { initInsns ->
            val idx = initInsns.indexOfFirst { (it.refOrNull() as? StringReference)?.string == "NORMAL" }
            if (idx >= 0) {
                initInsns.drop(idx + 1).take(6).firstNotNullOfOrNull { insn ->
                    if (insn.opcode == Opcode.SPUT_OBJECT) {
                        (insn.refOrNull() as? FieldReference)?.takeIf { it.type == buttonTypeClass.type }
                    } else null
                }
            } else null
        } ?: return

    val optionCtor = classDefBy(MEDIA_OPTION).methods.firstOrNull {
        it.name == "<init>" && it.params == listOf("Ljava/lang/String;", "I", "I")
    } ?: return

    val valuesStore = clinit.instructions.lastOrNull { insn ->
        insn.opcode == Opcode.SPUT_OBJECT && (insn.refOrNull() as? FieldReference)?.let {
            it.definingClass == MEDIA_OPTION && it.type == "[$MEDIA_OPTION"
        } == true
    } ?: return

    val clickClass = classDefBy(clickMethod.definingClass)
    val activityField = clickClass.fields.firstOrNull { it.type == FRAGMENT_ACTIVITY } ?: return
    val getMediaMethod = clickClass.methods.firstOrNull {
        !AccessFlags.STATIC.isSet(it.accessFlags) && it.parameterTypes.isEmpty() && it.returnType == mediaType
    } ?: clickClass.methods.firstOrNull {
        AccessFlags.STATIC.isSet(it.accessFlags) && it.params == listOf(clickClass.type) && it.returnType == mediaType
    } ?: return

    val uiClass = mutableClassDefBy(UI)
    uiClass.replaceStaticStub(
        "initPostOverflowEnum", 1,
        """
            invoke-static { }, $MEDIA_OPTION->values()[$MEDIA_OPTION
            return-void
        """,
    )
    uiClass.replaceStaticStub(
        "createPostOverflowOption", 5,
        """
            new-instance v0, $MEDIA_OPTION
            const-string v1, "FEUR_DOWNLOAD"
            invoke-direct { v0, v1, p0, p1 }, ${optionCtor.definingClass}->${optionCtor.name}(Ljava/lang/String;II)V
            return-object v0
        """,
    )
    uiClass.replaceStaticStub(
        "invokeAddPostOverflowOption", 12,
        """
            sget-object v0, ${normalConst.definingClass}->${normalConst.name}:${buttonTypeClass.type}
            check-cast p3, $MEDIA_OPTION
            move-object/from16 v1, p3
            check-cast p0, ${creatorClass.type}
            move-object/from16 v2, p0
            check-cast p1, ${addOptionMethod.params[3]}
            move-object/from16 v3, p1
            move-object/from16 v4, p4
            move-object/from16 v5, p2
            const/4 v6, 0x0
            invoke-static/range { v0 .. v6 }, ${creatorClass.type}->${addOptionMethod.name}(${addOptionMethod.params.joinToString("")})V
            return-void
        """,
    )

    // Append FEUR_DOWNLOAD to MediaOption$Option.$VALUES
    val arrReg = (valuesStore as OneRegisterInstruction).registerA
    clinit.addInstructions(
        valuesStore.location.index,
        """
            invoke-static/range { v$arrReg .. v$arrReg }, $UI->appendPostOverflowEnum([Ljava/lang/Object;)[Ljava/lang/Object;
            move-result-object v$arrReg
            check-cast v$arrReg, [$MEDIA_OPTION
        """,
    )

    // Add "Download" into the post overflow ArrayList
    val listCode = listMethod.instructions.toList()
    val modelType = addOptionMethod.params[3]
    val newModelIdx = listCode.indexOfFirst { insn ->
        insn.opcode == Opcode.NEW_INSTANCE && (insn.refOrNull() as? TypeReference)?.type == modelType
    }
    if (newModelIdx >= 0) {
        val creatorLoad = (newModelIdx - 1 downTo 0).firstNotNullOfOrNull { i ->
            if (listCode[i].opcode == Opcode.IGET_OBJECT &&
                (listCode[i].refOrNull() as? FieldReference)?.type == creatorClass.type
            ) listCode[i] as OneRegisterInstruction else null
        }
        val listInitIdx = (newModelIdx + 1 until minOf(listCode.size, newModelIdx + 10)).firstOrNull { i ->
            (listCode[i].opcode == Opcode.INVOKE_DIRECT || listCode[i].opcode == Opcode.INVOKE_DIRECT_RANGE) &&
                methodRef(listCode[i].refOrNull())?.let {
                    it.definingClass == "Ljava/util/ArrayList;" && it.name == "<init>"
                } == true
        }
        val listMoveIdx = (newModelIdx + 1 until minOf(listCode.size, newModelIdx + 8)).firstOrNull { i ->
            listCode[i].opcode == Opcode.MOVE_RESULT_OBJECT &&
                methodRef(listCode[i - 1].refOrNull())?.returnType == "Ljava/util/ArrayList;"
        }
        val insertAfter = listInitIdx ?: listMoveIdx
        val lReg = when {
            listInitIdx != null -> listCode[listInitIdx].invokeArgRegisterOrNull(0)
            listMoveIdx != null -> (listCode[listMoveIdx] as OneRegisterInstruction).registerA
            else -> null
        }
        if (creatorLoad != null && insertAfter != null && lReg != null) {
            val cReg = creatorLoad.registerA
            val mReg = (listCode[newModelIdx] as OneRegisterInstruction).registerA
            if (cReg <= 15 && mReg <= 15 && lReg <= 15) {
                listMethod.addInstructions(
                    insertAfter + 1,
                    "invoke-static { v$cReg, v$mReg, v$lReg }, $UI->addPostOverflowOption(Ljava/lang/Object;Ljava/lang/Object;Ljava/util/ArrayList;)V",
                )
            }
        }
    }

    // Include FEUR_DOWNLOAD in the simplified overflow menu whitelist so it isn't filtered out.
    PostOverflowWhitelistFingerprint.methodOrNull?.let { whitelistMethod ->
        val returns = whitelistMethod.instructions.filter { it.opcode == Opcode.RETURN_OBJECT }.reversed()
        for (ret in returns) {
            val reg = (ret as OneRegisterInstruction).registerA
            whitelistMethod.addInstructions(
                ret.location.index,
                """
                    invoke-static/range { v$reg .. v$reg }, $UI->includePostOverflowOption(Ljava/util/List;)Ljava/util/List;
                    move-result-object v$reg
                """,
            )
        }
    }

    // Intercept clicks on FEUR_DOWNLOAD
    if (clickMethod.localRegisterCount() >= 4) {
        val thisReg = clickMethod.thisRegisterIndex()
        val optReg = clickMethod.paramRegisterIndex(0)
        val stateField = carouselField?.let { cf ->
            clickClass.fields.firstOrNull { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == cf.definingClass }
        }
        val invokeMedia = if (AccessFlags.STATIC.isSet(getMediaMethod.accessFlags)) {
            "invoke-static { v0 }, ${getMediaMethod.definingClass}->${getMediaMethod.name}(${clickClass.type})$mediaType"
        } else {
            "invoke-virtual { v0 }, ${getMediaMethod.definingClass}->${getMediaMethod.name}()$mediaType"
        }
        val indexSmali = if (stateField != null) {
            """
                iget-object v3, v0, ${stateField.definingClass}->${stateField.name}:${stateField.type}
                if-eqz v3, :feur_idx_zero
                iget v3, v3, ${carouselField!!.definingClass}->${carouselField.name}:I
                goto :feur_idx_ready
                :feur_idx_zero
                const/4 v3, 0x0
                :feur_idx_ready
            """.trimIndent()
        } else {
            "const/4 v3, 0x0"
        }
        clickMethod.addInstructionsWithLabels(
            0,
            """
                move-object/from16 v1, v$optReg
                invoke-static { v1 }, $UI->isDownloadMenuOption(Ljava/lang/Object;)Z
                move-result v0
                if-eqz v0, :native_click
                move-object/from16 v0, v$thisReg
                iget-object v1, v0, ${activityField.definingClass}->${activityField.name}:$FRAGMENT_ACTIVITY
                $invokeMedia
                move-result-object v2
                $indexSmali
                invoke-static { v1, v2, v3 }, $UI->onPostOverflowDownload(Landroid/content/Context;Ljava/lang/Object;I)V
                return-void
            """,
            ExternalLabel("native_click", clickMethod.getInstruction(0)),
        )
    }
}

// --- 5. Reels (⋯ Overflow Menu) ----------------------------------------------

private fun BytecodePatchContext.hookReels(mediaType: String, carouselField: FieldReference?) {
    val controllerClass = matchedClassOrNull(ReelOverflowControllerFingerprint) ?: return
    val activityField = controllerClass.fields.firstOrNull { it.type == FRAGMENT_ACTIVITY }
        ?: controllerClass.fields.firstOrNull { it.type == "Landroid/app/Activity;" }
        ?: return

    val owner = mutableClassDefBy(controllerClass.type)
    // Find every overflow builder method on the controller (both A0C taking ClipsItem and A0D taking Media).
    val targetMethods = owner.methods.filter { method ->
        val code = method.implementation?.instructions?.toList() ?: return@filter false
        code.any { (it.refOrNull() as? StringReference)?.string == "ClipsOrganicMediaItemViewMoreOptionsController" } &&
            code.any { it.opcode == Opcode.NEW_INSTANCE }
    }
    if (targetMethods.isEmpty()) return

    // Resolve the IgMenuBottomSheetBuilder type from the NEW_INSTANCE right after the controller tag.
    val builderType = targetMethods.firstNotNullOfOrNull { method ->
        val code = method.implementation?.instructions?.toList().orEmpty()
        val tagIdx = code.indexOfFirst {
            (it.refOrNull() as? StringReference)?.string == "ClipsOrganicMediaItemViewMoreOptionsController"
        }
        if (tagIdx < 0) null
        else (tagIdx + 1 until minOf(code.size, tagIdx + 8)).firstNotNullOfOrNull { i ->
            if (code[i].opcode == Opcode.NEW_INSTANCE) (code[i].refOrNull() as? TypeReference)?.type else null
        }
    } ?: return

    val addItemCandidates = classDefBy(builderType).methods.filter { m ->
        !AccessFlags.STATIC.isSet(m.accessFlags) && m.returnType == "V" &&
            m.params == listOf(
                "Landroid/content/Context;",
                "Landroid/view/View\$OnClickListener;",
                "Ljava/lang/String;",
                "I",
            )
    }
    // Prefer the non-destructive white row overload: A04 (delegates to the 7-param helper with
    // isDestructive=false) or A03 (Kotlin null-checked non-destructive overload), avoiding the red destructive A02.
    val addItemMethod = addItemCandidates.firstOrNull { m ->
        m.implementation?.instructions?.any { insn ->
            methodRef(insn.refOrNull())?.let { ref ->
                ref.definingClass == builderType && ref.paramTypes == listOf(
                    "Landroid/content/Context;",
                    "Landroid/view/View\$OnClickListener;",
                    "Ljava/lang/String;",
                    "Ljava/lang/String;",
                    "I",
                    "Z",
                    "Z",
                )
            } == true
        } == true
    } ?: addItemCandidates.firstOrNull { m ->
        m.implementation?.instructions?.any { insn ->
            insn.opcode == Opcode.INVOKE_STATIC && methodRef(insn.refOrNull())?.returnType == "Z"
        } == true
    } ?: addItemCandidates.firstOrNull() ?: return

    mutableClassDefBy(UI).replaceStaticStub(
        "invokeAddReelOption", 5,
        """
            if-eqz p0, :done
            check-cast p0, $builderType
            invoke-virtual/range { p0 .. p4 }, $builderType->${addItemMethod.name}(Landroid/content/Context;Landroid/view/View${'$'}OnClickListener;Ljava/lang/String;I)V
            :done
            return-void
        """,
    )

    val clipsStateType = matchedClassOrNull(ClipsItemStateToStringFingerprint)?.type
    val clipsMediaStateField = if (clipsStateType != null && carouselField != null) {
        classDefBy(clipsStateType).fields.firstOrNull {
            !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == carouselField.definingClass
        }
    } else null

    val indexSmali = if (clipsStateType != null && clipsMediaStateField != null && carouselField != null) {
        """
            if-eqz p2, :idx_zero
            check-cast p2, $clipsStateType
            iget-object v1, p2, ${clipsMediaStateField.definingClass}->${clipsMediaStateField.name}:${clipsMediaStateField.type}
            if-eqz v1, :idx_zero
            iget v1, v1, ${carouselField.definingClass}->${carouselField.name}:I
            goto :idx_ready
            :idx_zero
            const/4 v1, 0x0
            :idx_ready
        """.trimIndent()
    } else {
        "const/4 v1, 0x0"
    }

    owner.addBridge(
        "feurstagramEnterReelMenu",
        listOf(controllerClass.type, "Ljava/lang/Object;", "Ljava/lang/Object;"),
        "V",
        registers = 5,
        """
            iget-object v0, p0, ${activityField.definingClass}->${activityField.name}:${activityField.type}
            $indexSmali
            invoke-static { v0, p1, v1 }, $UI->enterReelMenu(Landroid/content/Context;Ljava/lang/Object;I)V
            return-void
        """,
        AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
    )

    for (method in targetMethods) {
        if (method.localRegisterCount() < 3) continue
        val ctrlReg = if (AccessFlags.STATIC.isSet(method.accessFlags)) {
            val idx = method.params.indexOf(controllerClass.type)
            if (idx < 0) continue
            method.paramRegisterIndex(idx)
        } else {
            method.thisRegisterIndex()
        }
        val stateParamIdx = if (clipsStateType != null) method.params.indexOf(clipsStateType) else -1
        // Prefer direct Media parameter; fall back to ClipsItem parameter (holds Media, unwrapped at runtime).
        val mediaOrItemIdx = method.params.indexOf(mediaType).takeIf { it >= 0 }
            ?: method.params.indices.firstOrNull { idx ->
                val t = method.params[idx]
                t != controllerClass.type && t != clipsStateType &&
                    t.startsWith("LX/") &&
                    classDefByOrNull(t)?.fields?.any { !AccessFlags.STATIC.isSet(it.accessFlags) && it.type == mediaType } == true
            }
            ?: continue

        val mediaReg = method.paramRegisterIndex(mediaOrItemIdx)
        val stateMove = if (stateParamIdx >= 0) {
            "move-object/from16 v2, v${method.paramRegisterIndex(stateParamIdx)}"
        } else {
            "const/4 v2, 0x0"
        }

        // Collect all real menu builder <init> calls (skipping "InternalToolsProbe") and RETURN_VOIDs.
        val code = method.instructions.toList()
        val initSites = code.withIndex().filter { (idx, insn) ->
            (insn.opcode == Opcode.INVOKE_DIRECT || insn.opcode == Opcode.INVOKE_DIRECT_RANGE) &&
                methodRef(insn.refOrNull())?.let { it.definingClass == builderType && it.name == "<init>" } == true &&
                (maxOf(0, idx - 5) until idx).none { k ->
                    (code[k].refOrNull() as? StringReference)?.string == "InternalToolsProbe"
                }
        }.mapNotNull { (idx, insn) ->
            insn.invokeArgRegisterOrNull(0)?.let { reg -> idx to reg }
        }
        if (initSites.isEmpty()) continue

        val returnIndices = code.withIndex()
            .filter { it.value.opcode == Opcode.RETURN_VOID }
            .map { it.index }

        // Patch from bottom to top so earlier indices remain valid.
        val edits = (initSites.map { (idx, reg) -> idx + 1 to "invoke-static/range { v$reg .. v$reg }, $UI->onReelMenuCreated(Ljava/lang/Object;)V" } +
            returnIndices.map { idx -> idx to "invoke-static { }, $UI->exitReelMenu()V" })
            .sortedByDescending { it.first }

        for ((insertAt, smali) in edits) {
            method.addInstructions(insertAt, smali)
        }

        method.addInstructions(
            0,
            """
                move-object/from16 v0, v$ctrlReg
                move-object/from16 v1, v$mediaReg
                $stateMove
                invoke-static { v0, v1, v2 }, ${controllerClass.type}->feurstagramEnterReelMenu(${controllerClass.type}Ljava/lang/Object;Ljava/lang/Object;)V
            """,
        )
    }
}
