package org.shipwrights.enderkinesis.worldgen

import com.mojang.serialization.Codec
import net.minecraft.core.BlockPos
import net.minecraft.world.level.levelgen.feature.Feature
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration
import org.joml.Matrix3d
import org.joml.Quaterniond
import org.shipwrights.enderkinesis.body.CellProbe
import org.shipwrights.enderkinesis.body.MundaneConcretions
import org.shipwrights.enderkinesis.body.PendingConcretion
import org.shipwrights.enderkinesis.body.isEnclosed
import org.shipwrights.enderkinesis.body.uniformRotation

/** Picks a random point and turn in the origin cell, fully inside host stone. The server thread makes the VS body later. */
class MundaneConcretionFeature(codec: Codec<NoneFeatureConfiguration>) : Feature<NoneFeatureConfiguration>(codec) {

    // C2ME runs features in parallel, so all scratch is local to the call.
    override fun place(context: FeaturePlaceContext<NoneFeatureConfiguration>): Boolean {
        val level = context.level()
        val origin = context.origin()
        val random = context.random()
        val cx = origin.x + random.nextDouble()
        val cy = origin.y + random.nextDouble()
        val cz = origin.z + random.nextDouble()
        val rotation = uniformRotation(random.nextDouble(), random.nextDouble(), random.nextDouble(), Quaterniond())
        val cursor = BlockPos.MutableBlockPos()
        val host = CellProbe { x, y, z -> level.getBlockState(cursor.set(x, y, z)).`is`(MundaneConcretions.HOSTS) }
        if (!isEnclosed(cx, cy, cz, Matrix3d().set(rotation), host)) return false
        MundaneConcretions.queueSpawn(level.level.dimension(), PendingConcretion(origin.asLong(), cx, cy, cz, rotation))
        return true
    }
}
