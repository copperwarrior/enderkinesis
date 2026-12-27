package org.shipwrights.enderkinesis.construction

import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.chat.Component

/** Why a plan is not stored. A reason with no [text] shows nothing; the log holds the detail of a [FAILED] one. */
enum class PlanRefusal(private val key: String?) {
    TOO_LARGE("message.enderkinesis.plan.too_large"),
    FULL("message.enderkinesis.plan.full"),
    EMPTY("message.enderkinesis.plan.empty"),
    RUNNING(null),
    FAILED(null);

    val text: Component? get() = key?.let { Component.translatable(it) }
}

/**
 * The server's answer to one upload: [ref] is the stored plan, or null when the server refused it for [refusal].
 * [missingBlocks] is true when this upload stored the plan without some of the file's blocks.
 */
data class PlanUploadResult(val ref: PlanRef?, val refusal: PlanRefusal? = null, val missingBlocks: Boolean = false) {
    val accepted: Boolean get() = ref != null
}

fun FriendlyByteBuf.writePlanUploadResult(result: PlanUploadResult) {
    writeNullable(result.ref) { buf, ref -> buf.writePlanRef(ref) }
    writeNullable(result.refusal) { buf, refusal -> buf.writeEnum(refusal) }
    writeBoolean(result.missingBlocks)
}

fun FriendlyByteBuf.readPlanUploadResult(): PlanUploadResult {
    val ref = readNullable { it.readPlanRef() }
    val refusal = readNullable { it.readEnum(PlanRefusal::class.java) }
    return PlanUploadResult(ref, refusal, readBoolean())
}
