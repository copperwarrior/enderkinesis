package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.block.GasVentBlock
import org.shipwrights.enderkinesis.spell.GasField
import org.shipwrights.enderkinesis.spell.GasJetTuning
import org.shipwrights.enderkinesis.spell.GasKind
import org.shipwrights.enderkinesis.spell.JetCapture
import org.shipwrights.enderkinesis.spell.JetTarget
import org.shipwrights.enderkinesis.util.colliderClip
import org.valkyrienskies.core.api.ships.Ship

/**
 * Where a breath at the vent at [ventPos] aims, in the vent's frame, into [out]: the middle of its intake cell (behind the
 * vent, so the vent's own outflow cannot blow the stream back) when the mouth sees it, else the open intake face nearest
 * the mouth that it sees, else the middle anyway. A duct-fed vent is its own intake. Null when the intake cell is closed.
 */
@Suppress("LongParameterList") // The vent, its frame, the mouth and the result.
internal fun ventAimPoint(
    level: ServerLevel, ventPos: BlockPos, state: BlockState, vent: GasVentBlock, ship: Ship?, mouth: Vector3d, out: Vector3d,
): Vector3d? {
    val intake = vent.feedPos(level, state, ventPos)
    // A duct-fed vent takes a feed into the vent itself, through its four side faces.
    val throughVent = intake == ventPos
    if (!throughVent && !GasField.open(level, intake)) return null
    val toVent = state.getValue(BlockStateProperties.FACING)
    out.set(intake.x + HALF, intake.y + HALF, intake.z + HALF)
    if (!throughVent && sees(level, ship, mouth, out)) return out
    var best = Double.MAX_VALUE
    val face = Vector3d()
    val world = Vector3d()
    for (d in Direction.entries) {
        // The face toward the vent is the vent's back; the stream can only come in through the other five.
        if (d == toVent || (throughVent && d == toVent.opposite) || !GasField.open(level, intake.relative(d))) continue
        face.set(intake.x + HALF + d.stepX * FACE_IN, intake.y + HALF + d.stepY * FACE_IN, intake.z + HALF + d.stepZ * FACE_IN)
        toWorld(ship, face, world)
        val dist = world.distanceSquared(mouth)
        if (dist >= best || !sees(level, ship, mouth, face)) continue
        best = dist
        out.set(face)
    }
    if (best == Double.MAX_VALUE) out.set(intake.x + HALF, intake.y + HALF, intake.z + HALF)
    return out
}

/** The capture of a breath at the vent at [ventPos]: the vent's own intake path, up to what it can send now. */
internal fun ventCapture(ventPos: BlockPos): JetCapture = JetCapture { level, mass ->
    val server = level as? ServerLevel ?: return@JetCapture GONE
    val state = server.getBlockState(ventPos)
    val vent = state.block as? GasVentBlock ?: return@JetCapture GONE
    // Room for one tick of breath waits in the intake, like one feed of the Hrass Sack.
    val room = vent.intakeRoom(server, ventPos, state, GasKind.DRAKE_BREATH, maxOf(mass, GasJetTuning.MASS_PER_TICK))
    val give = minOf(room, mass)
    if (give <= 0f) 0f else vent.feed(server, ventPos, state, GasKind.DRAKE_BREATH, give)
}

/** A capture target at the middle of the intake cell of the vent at [ventPos], in frame [frame]. */
internal fun ventTarget(level: ServerLevel, ventPos: BlockPos, state: BlockState, vent: GasVentBlock, frame: Long): JetTarget {
    val intake = vent.feedPos(level, state, ventPos)
    return JetTarget().apply {
        this.frame = frame
        point.set(intake.x + HALF, intake.y + HALF, intake.z + HALF)
        radius = CAPTURE_RADIUS
        take = ventCapture(ventPos.immutable())
    }
}

private fun toWorld(ship: Ship?, local: Vector3d, out: Vector3d): Vector3d {
    out.set(local)
    ship?.transform?.shipToWorld?.transformPosition(out)
    return out
}

private fun sees(level: ServerLevel, ship: Ship?, mouth: Vector3d, local: Vector3d): Boolean {
    val p = toWorld(ship, local, Vector3d())
    val to = Vec3(p.x, p.y, p.z)
    val hit = level.clip(colliderClip(Vec3(mouth.x, mouth.y, mouth.z), to))
    return hit.type == HitResult.Type.MISS || hit.location.distanceToSqr(to) < SIGHT_SLACK_SQR
}

private const val HALF = 0.5
/** A face aim point sits this far out from the cell middle, just inside the face. */
private const val FACE_IN = 0.45
/** Parcels within this many blocks of the intake middle enter the intake. */
private const val CAPTURE_RADIUS = 0.8
private const val SIGHT_SLACK_SQR = 0.3 * 0.3
private const val GONE = -1f
