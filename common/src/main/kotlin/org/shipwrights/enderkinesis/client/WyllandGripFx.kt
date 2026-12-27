package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.LightTexture
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.resources.ResourceLocation
import net.minecraft.util.Mth
import org.joml.Matrix4d
import org.joml.Matrix4f
import org.joml.Vector3d
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.item.WyllandTomeItem
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.api.render.ShipMaterial
import org.valkyrienskies.mod.api.render.ShipMaterialSelection
import org.valkyrienskies.mod.api.render.ShipRenderView
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/** Grip sigil and ripple runes on a ship that the Wylland Tome holds. All state is in shipyard coordinates
 *  and belongs to the client thread: the tick, the render pass and the chunk hooks all run there. */
@OptIn(GameTickOnly::class)
object WyllandGripFx {
    private const val RADIUS = WyllandTomeItem.GRIP_AREA_RADIUS
    private const val MAX_FACES = 4096
    private const val MOVE_SQR = 1.0e-4
    private const val GLYPHS = 26

    private const val RING_SPEED = 0.12
    private const val RING_CYCLE = RADIUS + 1.5
    private const val FRONT_HIT = 0.6
    private const val FRONT_RESET = 0.1
    private const val LIT_DECAY = 0.95f
    private const val LIT_WEIGHT = 0.85
    private const val OWN_RATE = 0.03
    private const val OWN_PEAK = 0.7
    private const val DECAL_HALF = 0.39f
    private const val DECAL_LIFT = 0.01f
    private const val MIN_ALPHA = 0.004

    private const val SIGIL_GLYPHS = 16
    private const val SIGIL_RADIUS = 0.55
    private const val SIGIL_BREATH = 0.06
    private const val SIGIL_BREATH_RATE = 0.2
    private const val SIGIL_TURN = 0.06
    private const val SIGIL_LIFT = 0.08
    private const val SIGIL_HALF = 0.08
    private const val SIGIL_CYCLE = 0.1
    private const val SIGIL_BRIGHT_EVERY = 4
    private const val SIGIL_ALPHA = 0.75f
    private const val SIGIL_BRIGHT_ALPHA = 1.0f

    private val INK_R = (EnchantedBookBeamParticle.GOLD_R * 255).toInt()
    private val INK_G = (EnchantedBookBeamParticle.GOLD_G * 255).toInt()
    private val INK_B = (EnchantedBookBeamParticle.GOLD_B * 255).toInt()
    private val DIRECTIONS = Direction.values()

    private var active = false
    private var dirty = false
    private var shipId = 0L
    private var ticks = 0L
    private val grip = Vector3d()
    private val normal = Vector3d()

    // Face centres are offsets from the grip point, so floats keep their precision far out in the shipyard.
    private var faceCount = 0
    private val faceX = FloatArray(MAX_FACES)
    private val faceY = FloatArray(MAX_FACES)
    private val faceZ = FloatArray(MAX_FACES)
    private val faceDir = ByteArray(MAX_FACES)
    private val faceDist = FloatArray(MAX_FACES)
    private val faceFall = FloatArray(MAX_FACES)
    private val facePhase = FloatArray(MAX_FACES)
    private val faceGlyph = ByteArray(MAX_FACES)
    private val faceLit = FloatArray(MAX_FACES)
    private val faceHit = BooleanArray(MAX_FACES)
    private val faceKey = LongArray(MAX_FACES)

    // A rebuild carries each face's glyph, phase and lit state forward, so a block change does not make the runes pop.
    private var prevCount = 0
    private val prevKey = LongArray(MAX_FACES)
    private val prevDir = ByteArray(MAX_FACES)
    private val prevPhase = FloatArray(MAX_FACES)
    private val prevGlyph = ByteArray(MAX_FACES)
    private val prevLit = FloatArray(MAX_FACES)
    private val prevHit = BooleanArray(MAX_FACES)
    private val prevFirst = Long2IntOpenHashMap().apply { defaultReturnValue(-1) }

    private val cursor = BlockPos.MutableBlockPos()
    private val neighbour = BlockPos.MutableBlockPos()
    private val toCamera = Matrix4d()
    private val toCameraF = Matrix4f()
    private val pose = Matrix4f()
    private var ringMaterial: ShipMaterial? = null

    // Vanilla sga_* glyphs are drawn from the top-left of the sprite, so each glyph uses only its drawn pixels.
    private val glyphSprite = arrayOfNulls<Sprite>(GLYPHS)
    private val glyphU0 = FloatArray(GLYPHS)
    private val glyphU1 = FloatArray(GLYPHS)
    private val glyphV0 = FloatArray(GLYPHS)
    private val glyphV1 = FloatArray(GLYPHS)
    private val glyphScaleU = FloatArray(GLYPHS)
    private val glyphScaleV = FloatArray(GLYPHS)

    /** VS2 reads the material list when the shaders load, so call this from the early client init. */
    fun registerEarly() {
        ringMaterial = vsApi.registerShipMaterial(EnderkinesisMod.id("wylland_ring"))
        vsApi.registerShipMaterialSelector { ship, view -> selectRing(ship, view) }
    }

    // The ring glow is the wylland_ring material. Its positions are shipyard less the claim start in X and Z.
    private fun selectRing(ship: ClientShip, view: ShipRenderView): ShipMaterialSelection? {
        if (!active || ship.id != shipId || !WyllandTomeClient.isGrabbing()) return null
        val material = ringMaterial ?: return null
        val claim = ship.chunkClaim
        return ShipMaterialSelection(
            material, x = ring(ticks + view.partialTick.toDouble()).toFloat(),
            y = (grip.x - (claim.xStart shl 4)).toFloat(), z = grip.y.toFloat(), w = (grip.z - (claim.zStart shl 4)).toFloat(),
        )
    }

    /** [nx], [ny], [nz] is the gripped face normal in shipyard axes. NaN values mean the grip is not known yet. */
    fun update(id: Long, gx: Double, gy: Double, gz: Double, nx: Float, ny: Float, nz: Float) {
        val n2 = nx * nx + ny * ny + nz * nz
        if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite() || !n2.isFinite() || n2 < 0.5f) {
            clear()
            return
        }
        if (active && id == shipId && grip.distanceSquared(gx, gy, gz) < MOVE_SQR &&
            normal.distanceSquared(nx.toDouble(), ny.toDouble(), nz.toDouble()) < MOVE_SQR
        ) return
        if (!active || id != shipId) ticks = 0L
        active = true
        dirty = true
        shipId = id
        grip.set(gx, gy, gz)
        normal.set(nx.toDouble(), ny.toDouble(), nz.toDouble()).normalize()
    }

    fun clear() {
        active = false
        faceCount = 0
    }

    @JvmStatic
    fun onBlockChanged(pos: BlockPos) {
        if (!active || dirty) return
        val reach = RADIUS + 1.0
        if (abs(pos.x + 0.5 - grip.x) <= reach && abs(pos.y + 0.5 - grip.y) <= reach && abs(pos.z + 0.5 - grip.z) <= reach) {
            dirty = true
        }
    }

    @JvmStatic
    fun onChunkLoaded(chunkX: Int, chunkZ: Int) {
        if (!active || dirty) return
        val reach = RADIUS + 1.0
        if (chunkX in (Mth.floor(grip.x - reach) shr 4)..(Mth.floor(grip.x + reach) shr 4) &&
            chunkZ in (Mth.floor(grip.z - reach) shr 4)..(Mth.floor(grip.z + reach) shr 4)
        ) {
            dirty = true
        }
    }

    fun tick(mc: Minecraft) {
        if (!active) return
        val level = mc.level ?: return
        if (dirty) rebuild(level)
        ticks++
        val ring = ring(ticks.toDouble())
        val random = level.random
        for (i in 0 until faceCount) {
            val front = front(faceDist[i], ring)
            if (front > FRONT_HIT && !faceHit[i]) {
                faceHit[i] = true
                faceGlyph[i] = random.nextInt(GLYPHS).toByte()
                faceLit[i] = 1f
            }
            if (front < FRONT_RESET) faceHit[i] = false
            faceLit[i] *= LIT_DECAY
        }
    }

    /** Scans only the cube round the grip sphere, so the loop has a fixed bound. */
    private fun rebuild(level: ClientLevel) {
        dirty = false
        keepPrevious()
        faceCount = 0
        val random = level.random
        for (x in Mth.floor(grip.x - RADIUS)..Mth.floor(grip.x + RADIUS)) {
            for (y in Mth.floor(grip.y - RADIUS)..Mth.floor(grip.y + RADIUS)) {
                for (z in Mth.floor(grip.z - RADIUS)..Mth.floor(grip.z + RADIUS)) {
                    cursor.set(x, y, z)
                    val state = level.getBlockState(cursor)
                    if (state.isAir || !state.isCollisionShapeFullBlock(level, cursor)) continue
                    for (d in DIRECTIONS.indices) {
                        if (faceCount == MAX_FACES) return
                        addFace(level, d, random.nextFloat(), random.nextInt(GLYPHS))
                    }
                }
            }
        }
    }

    private fun keepPrevious() {
        prevCount = faceCount
        System.arraycopy(faceKey, 0, prevKey, 0, faceCount)
        System.arraycopy(faceDir, 0, prevDir, 0, faceCount)
        System.arraycopy(facePhase, 0, prevPhase, 0, faceCount)
        System.arraycopy(faceGlyph, 0, prevGlyph, 0, faceCount)
        System.arraycopy(faceLit, 0, prevLit, 0, faceCount)
        System.arraycopy(faceHit, 0, prevHit, 0, faceCount)
        prevFirst.clear()
        for (i in faceCount - 1 downTo 0) prevFirst.put(prevKey[i], i)
    }

    /** Index of the previous face on the same block and side, or -1. Faces of one block are adjacent. */
    private fun previous(key: Long, d: Int): Int {
        var i = prevFirst.get(key)
        if (i < 0) return -1
        while (i < prevCount && prevKey[i] == key) {
            if (prevDir[i].toInt() == d) return i
            i++
        }
        return -1
    }

    private fun addFace(level: ClientLevel, d: Int, phase: Float, glyph: Int) {
        val dir = DIRECTIONS[d]
        val cx = cursor.x + 0.5 + dir.stepX * 0.5 - grip.x
        val cy = cursor.y + 0.5 + dir.stepY * 0.5 - grip.y
        val cz = cursor.z + 0.5 + dir.stepZ * 0.5 - grip.z
        val dist = sqrt(cx * cx + cy * cy + cz * cz)
        if (dist >= RADIUS) return
        neighbour.setWithOffset(cursor, dir)
        if (level.getBlockState(neighbour).isSolidRender(level, neighbour)) return
        val i = faceCount++
        val x = dist / RADIUS
        faceX[i] = cx.toFloat()
        faceY[i] = cy.toFloat()
        faceZ[i] = cz.toFloat()
        faceDir[i] = d.toByte()
        faceDist[i] = dist.toFloat()
        faceFall[i] = ((1 - x * x) * (1 - x * x)).toFloat()
        val key = cursor.asLong()
        faceKey[i] = key
        val p = previous(key, d)
        if (p < 0) {
            facePhase[i] = phase
            faceGlyph[i] = glyph.toByte()
            faceLit[i] = 0f
            faceHit[i] = false
        } else {
            facePhase[i] = prevPhase[p]
            faceGlyph[i] = prevGlyph[p]
            faceLit[i] = prevLit[p]
            faceHit[i] = prevHit[p]
        }
    }

    private fun ring(time: Double): Double = time * RING_SPEED % RING_CYCLE

    private fun front(dist: Float, ring: Double): Double {
        val e = dist - ring
        return exp(-e * e / WYLLAND_RING_WIDTH)
    }

    fun renderAll(poseStack: PoseStack, buffers: MultiBufferSource, camX: Double, camY: Double, camZ: Double, partialTick: Float) {
        if (!active || !WyllandTomeClient.isGrabbing()) return
        val level = Minecraft.getInstance().level ?: return
        val ship = level.shipObjectWorld.loadedShips.getById(shipId) as? ClientShip ?: return
        // In double first: the shipyard and world translations are large and cancel out.
        toCamera.translation(-camX, -camY, -camZ).mul(ship.renderTransform.shipToWorld).translate(grip.x, grip.y, grip.z)
        toCameraF.set(toCamera)
        pose.set(poseStack.last().pose()).mul(toCameraF)
        val time = ticks + partialTick.toDouble()
        val ring = ring(time)
        if (!SpellVfxRenderTypes.isReady()) return
        val glyphs = buffers.getBuffer(SpellVfxRenderTypes.glow(PARTICLE_ATLAS))
        for (i in 0 until faceCount) {
            val a = maxOf(front(faceDist[i], ring), faceLit[i] * LIT_WEIGHT, own(facePhase[i], time)) * faceFall[i]
            if (a >= MIN_ALPHA) face(glyphs, i, DECAL_HALF, DECAL_LIFT, alpha(a), faceGlyph[i].toInt())
        }
        sigil(glyphs, time)
    }

    private fun own(phase: Float, time: Double): Double {
        val s = sin(OWN_RATE * time + phase * Math.PI * 2).coerceAtLeast(0.0)
        val s2 = s * s
        val s4 = s2 * s2
        return s4 * s4 * s2 * OWN_PEAK
    }

    private fun alpha(a: Double): Int = (a * 255).toInt().coerceIn(0, 255)

    /** A glyph quad on face [i]. */
    @Suppress("LongParameterList") // Vertex emit: each value is needed per corner.
    private fun face(c: VertexConsumer, i: Int, half: Float, lift: Float, a: Int, glyph: Int) {
        val dir = DIRECTIONS[faceDir[i].toInt()]
        val nx = dir.stepX.toFloat()
        val ny = dir.stepY.toFloat()
        val nz = dir.stepZ.toFloat()
        val ux = if (dir.stepX != 0) 0f else 1f
        val uy = if (dir.stepX != 0) 1f else 0f
        val vx = -nz * uy
        val vy = nz * ux
        val vz = nx * uy - ny * ux
        quad(
            c, faceX[i] + nx * lift, faceY[i] + ny * lift, faceZ[i] + nz * lift,
            ux * half, uy * half, 0f, vx * half, vy * half, vz * half, a, glyph,
        )
    }

    private fun sigil(c: VertexConsumer, time: Double) {
        val nx = normal.x
        val ny = normal.y
        val nz = normal.z
        // First in-plane axis: normal × up, or normal × east when the face looks up or down.
        val flat = abs(ny) < 0.9
        var ax = if (flat) -nz else 0.0
        var ay = if (flat) 0.0 else nz
        var az = if (flat) nx else -ny
        val len = sqrt(ax * ax + ay * ay + az * az)
        ax /= len; ay /= len; az /= len
        val bx = ny * az - nz * ay
        val by = nz * ax - nx * az
        val bz = nx * ay - ny * ax
        val radius = SIGIL_RADIUS + SIGIL_BREATH * sin(SIGIL_BREATH_RATE * time)
        val cycle = floor(time * SIGIL_CYCLE).toInt()
        for (k in 0 until SIGIL_GLYPHS) {
            val angle = k * Math.PI * 2 / SIGIL_GLYPHS + SIGIL_TURN * time
            val co = cos(angle)
            val si = sin(angle)
            // Radial axis is the glyph's up, so each glyph stands on the ring.
            val rx = ax * co + bx * si
            val ry = ay * co + by * si
            val rz = az * co + bz * si
            val tx = bx * co - ax * si
            val ty = by * co - ay * si
            val tz = bz * co - az * si
            val a = if (k % SIGIL_BRIGHT_EVERY == 0) SIGIL_BRIGHT_ALPHA else SIGIL_ALPHA
            quad(
                c,
                (nx * SIGIL_LIFT + rx * radius).toFloat(),
                (ny * SIGIL_LIFT + ry * radius).toFloat(),
                (nz * SIGIL_LIFT + rz * radius).toFloat(),
                (tx * SIGIL_HALF).toFloat(), (ty * SIGIL_HALF).toFloat(), (tz * SIGIL_HALF).toFloat(),
                (rx * SIGIL_HALF).toFloat(), (ry * SIGIL_HALF).toFloat(), (rz * SIGIL_HALF).toFloat(),
                alpha(a.toDouble()), Math.floorMod(k * 7 + cycle, GLYPHS),
            )
        }
    }

    /** Centre (x, y, z), half axes u (glyph right) and v (glyph up), in grip-relative shipyard axes. */
    @Suppress("LongParameterList") // Vertex emit: each value is needed per corner.
    private fun quad(
        c: VertexConsumer, x: Float, y: Float, z: Float,
        ux: Float, uy: Float, uz: Float, vx: Float, vy: Float, vz: Float, a: Int, glyph: Int,
    ) {
        val sprite = glyphBounds(glyph)
        val su = glyphScaleU[glyph]
        val sv = glyphScaleV[glyph]
        val ax = ux * su; val ay = uy * su; val az = uz * su
        val bx = vx * sv; val by = vy * sv; val bz = vz * sv
        val u0 = glyphU0[glyph]; val u1 = glyphU1[glyph]
        val v0 = glyphV0[glyph]; val v1 = glyphV1[glyph]
        corner(c, x - ax - bx, y - ay - by, z - az - bz, u0, v1, a, sprite)
        corner(c, x + ax - bx, y + ay - by, z + az - bz, u1, v1, a, sprite)
        corner(c, x + ax + bx, y + ay + by, z + az + bz, u1, v0, a, sprite)
        corner(c, x - ax + bx, y - ay + by, z - az + bz, u0, v0, a, sprite)
    }

    /** Finds the drawn pixel box of [glyph] again only when SpellArt hands out a new sprite after a resource reload. */
    private fun glyphBounds(glyph: Int): Sprite {
        val sprite = SpellArt.glyph(glyph)
        if (glyphSprite[glyph] === sprite) return sprite
        glyphSprite[glyph] = sprite
        val atlas = Minecraft.getInstance().textureManager.getTexture(PARTICLE_ATLAS) as TextureAtlas
        val contents = atlas.getSprite(ResourceLocation(SpellArt.glyphName(glyph))).contents()
        val w = contents.width()
        val h = contents.height()
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        for (py in 0 until h) for (px in 0 until w) {
            if (contents.isTransparent(0, px, py)) continue
            if (px < x0) x0 = px
            if (px > x1) x1 = px
            if (py < y0) y0 = py
            if (py > y1) y1 = py
        }
        if (x1 < 0) { x0 = 0; y0 = 0; x1 = w - 1; y1 = h - 1 }
        val bw = (x1 - x0 + 1).toFloat()
        val bh = (y1 - y0 + 1).toFloat()
        val big = maxOf(bw, bh)
        glyphU0[glyph] = x0.toFloat() / w
        glyphU1[glyph] = (x1 + 1).toFloat() / w
        glyphV0[glyph] = y0.toFloat() / h
        glyphV1[glyph] = (y1 + 1).toFloat() / h
        glyphScaleU[glyph] = bw / big
        glyphScaleV[glyph] = bh / big
        return sprite
    }

    @Suppress("LongParameterList") // Vertex emit: each value is needed per corner.
    private fun corner(c: VertexConsumer, x: Float, y: Float, z: Float, u: Float, v: Float, a: Int, sprite: Sprite) {
        c.vertex(pose, x, y, z)
        c.uv(sprite.u(u), sprite.v(v)).color(INK_R, INK_G, INK_B, a).uv2(LightTexture.FULL_BRIGHT).endVertex()
    }
}
