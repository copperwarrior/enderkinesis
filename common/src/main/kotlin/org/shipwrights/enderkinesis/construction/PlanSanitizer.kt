package org.shipwrights.enderkinesis.construction

import com.mojang.datafixers.DataFixer
import com.mojang.serialization.Dynamic
import net.minecraft.SharedConstants
import net.minecraft.core.Vec3i
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtOps
import net.minecraft.nbt.NbtUtils
import net.minecraft.network.chat.Component
import net.minecraft.util.datafix.fixes.References

/**
 * What a plan check found. [size] is null when the plan is refused for [refusal]. The [findings] are for the log only.
 * [missingBlocks] is true when blocks of the source are not in the plan; lost block data, such as a chest's items, is not that.
 */
class PlanCheck(
    val size: Vec3i?, val nonAir: Long, val findings: List<String>, val refusal: PlanRefusal? = null, val missingBlocks: Boolean = false,
) {
    val accepted: Boolean get() = size != null
}

private const val MAX_LOGGED_NAMES = 8
private const val MAX_LOGGED_NAME = 128

private val AIR_NAMES = setOf("minecraft:air", "minecraft:cave_air", "minecraft:void_air")
private const val STRUCTURE_VOID_NAME = "minecraft:structure_void"
private val ADMIN_BLOCKS = setOf(
    "minecraft:command_block", "minecraft:chain_command_block", "minecraft:repeating_command_block",
    "minecraft:structure_block", "minecraft:jigsaw",
)

/** The thought about a plan with [PlanCheck.missingBlocks]. */
fun unclearPlanThought(): Component = Component.translatable("message.enderkinesis.plan.unclear")

fun refusedPlan(refusal: PlanRefusal, detail: String) = PlanCheck(null, 0, listOf(detail), refusal)

internal fun strippedDataFinding(blocks: Long) = "removed the stored data of $blocks blocks"

private fun namespaced(name: String): String = if (':' in name) name else "minecraft:$name"

/**
 * Cleans one palette entry at a time: data-fix, structure void to [planKeepTag], unknown blocks to air, admin blocks
 * to air unless [keepAdminBlocks].
 * [fix] and [canonical] default to the vanilla data fixer and registry; tests pass plain functions.
 */
class PlanPaletteSanitizer(
    private val isKnownBlock: (String) -> Boolean,
    private val keepAdminBlocks: Boolean,
    private val fix: (CompoundTag, Int) -> CompoundTag,
    private val canonical: (CompoundTag) -> CompoundTag,
) : PlanPaletteMapper {
    private val unknown = LinkedHashSet<String>()
    private val stripped = LinkedHashSet<String>()

    /** What became air, for the log. */
    val findings: List<String> get() = listOfNotNull(namesLine("unknown blocks", unknown), namesLine("admin blocks", stripped))

    override fun map(raw: CompoundTag, dataVersion: Int): CompoundTag? {
        val fixed = fix(raw, dataVersion)
        val name = namespaced(fixed.getString("Name"))
        if (name in AIR_NAMES) return null
        if (name == STRUCTURE_VOID_NAME) return planKeepTag()
        val removed = when {
            !isKnownBlock(name) -> unknown
            !keepAdminBlocks && name in ADMIN_BLOCKS -> stripped
            else -> null
        }
        if (removed != null) {
            removed += name
            return null
        }
        return canonical(fixed).takeIf { namespaced(it.getString("Name")) !in AIR_NAMES }
    }

    companion object {
        /** Worker-thread safe: only the frozen block registry and the data fixer. */
        fun vanilla(fixer: DataFixer, trusted: Boolean) = PlanPaletteSanitizer(
            ::isKnownPlanBlock,
            keepAdminBlocks = trusted,
            fix = { tag, version -> fixBlockState(fixer, tag, version) },
            canonical = { NbtUtils.writeBlockState(readPlanState(it)) },
        )

        // Structure palettes are the BLOCK_STATE type in the vanilla STRUCTURE schema, so one entry fixes alone.
        private fun fixBlockState(fixer: DataFixer, tag: CompoundTag, version: Int): CompoundTag {
            val current = SharedConstants.getCurrentVersion().dataVersion.version
            if (version >= current) return tag
            val fixed = fixer.update(References.BLOCK_STATE, Dynamic(NbtOps.INSTANCE, tag), version, current).value
            return fixed as? CompoundTag ?: tag
        }
    }
}

/** The check of a finished conversion, plus what the palette cleaning found. */
fun planCheckOf(result: PlanConversion, paletteFindings: List<String>): PlanCheck {
    if (result is PlanConversion.Refused) return refusedPlan(result.reason, result.detail)
    val done = result as PlanConversion.Done
    val findings = ArrayList(paletteFindings)
    if (done.dropped > 0) findings += "dropped ${done.dropped} blocks outside the plan"
    if (done.strippedData > 0) findings += strippedDataFinding(done.strippedData)
    return PlanCheck(done.size, done.nonAir, findings, missingBlocks = paletteFindings.isNotEmpty() || done.dropped > 0)
}

// The names come from an uploaded file, so control characters go and the length is capped.
private fun namesLine(what: String, names: Set<String>): String? {
    if (names.isEmpty()) return null
    val shown = names.take(MAX_LOGGED_NAMES).joinToString { name -> name.take(MAX_LOGGED_NAME).filterNot(Char::isISOControl) }
    val more = names.size - MAX_LOGGED_NAMES
    return if (more > 0) "$what: $shown and $more more" else "$what: $shown"
}
