package org.shipwrights.enderkinesis.entity

import com.mojang.brigadier.StringReader
import com.mojang.serialization.Codec
import net.minecraft.core.particles.ParticleOptions
import net.minecraft.core.particles.ParticleType
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.FriendlyByteBuf

class MissileBurstOptions(private val particleType: ParticleType<MissileBurstOptions>, val scale: Float) : ParticleOptions {
    override fun getType(): ParticleType<MissileBurstOptions> = particleType

    override fun writeToNetwork(buf: FriendlyByteBuf) {
        buf.writeFloat(scale)
    }

    override fun writeToString(): String = "${BuiltInRegistries.PARTICLE_TYPE.getKey(particleType)} $scale"

    class Type : ParticleType<MissileBurstOptions>(false, DESERIALIZER) {
        private val codec: Codec<MissileBurstOptions> =
            Codec.FLOAT.xmap({ MissileBurstOptions(this, it) }, MissileBurstOptions::scale)

        override fun codec(): Codec<MissileBurstOptions> = codec
    }

    companion object {
        @Suppress("DEPRECATION") // ParticleType in 1.20.1 still requires the deprecated Deserializer.
        private val DESERIALIZER = object : ParticleOptions.Deserializer<MissileBurstOptions> {
            override fun fromCommand(type: ParticleType<MissileBurstOptions>, reader: StringReader): MissileBurstOptions {
                reader.expect(' ')
                return MissileBurstOptions(type, reader.readFloat())
            }

            override fun fromNetwork(type: ParticleType<MissileBurstOptions>, buf: FriendlyByteBuf): MissileBurstOptions =
                MissileBurstOptions(type, buf.readFloat())
        }
    }
}
