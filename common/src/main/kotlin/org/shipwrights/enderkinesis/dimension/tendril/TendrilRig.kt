package org.shipwrights.enderkinesis.dimension.tendril

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/** Numbers are Blockbench Java-entity px (y down), as in TentacleModel, so an artist's export drops in unchanged. */
class TendrilBone(
    val name: String,
    /** Index of the parent bone, or -1 for the root. The root pivot is the tendril base. */
    val parent: Int,
    val offset: DoubleArray,
    val from: DoubleArray,
    val size: DoubleArray,
    val u: Int,
    val v: Int,
)

class TendrilRig(
    val texture: String,
    /** Glow layer drawn full bright over [texture], same UVs; null when the art has none. */
    val emissiveTexture: String?,
    val textureWidth: Int,
    val textureHeight: Int,
    /** Model px that make the full tendril height. */
    val referenceHeightPx: Double,
    val bones: List<TendrilBone>,
    /** Each pose holds x, y, z degrees for each bone. */
    val restPoses: List<DoubleArray>,
)

/** Linear keyframes: rotations in degrees with the Minecraft model-part sign, moves in model px added to the bone offset. */
class TendrilClip(
    val length: Double,
    val loop: Boolean,
    /** Seconds into the clip where a sound pass starts (the sweep arcs). */
    val markers: DoubleArray,
    /** Per bone: t, x, y, z for each key, in time order; null when the clip does not move the bone. */
    private val rotations: Array<DoubleArray?>,
    private val moves: Array<DoubleArray?>,
) {
    fun localTime(time: Double): Double =
        if (loop) ((time % length) + length) % length else time.coerceIn(0.0, length)

    /** Adds the rotations and moves at [time] seconds to [angles] and [offsets] (3 per bone). */
    fun addTo(time: Double, angles: DoubleArray, offsets: DoubleArray) {
        val t = localTime(time)
        addTracks(rotations, t, angles)
        addTracks(moves, t, offsets)
    }

    private fun addTracks(tracks: Array<DoubleArray?>, t: Double, out: DoubleArray) {
        for (b in tracks.indices) {
            val k = tracks[b] ?: continue
            val keys = k.size / 4
            var i = 0
            var hi = maxOf(keys - 2, 0)
            while (i < hi) {
                val mid = (i + hi) ushr 1
                if (t > k[(mid + 1) * 4]) i = mid + 1 else hi = mid
            }
            val a = i * 4
            val c = if (keys > 1) a + 4 else a
            val span = k[c] - k[a]
            val f = if (span > 0.0) ((t - k[a]) / span).coerceIn(0.0, 1.0) else 0.0
            for (j in 1..3) out[b * 3 + j - 1] += k[a + j] + (k[c + j] - k[a + j]) * f
        }
    }
}

/** [up] holds the looping clips that the up phase picks from at random. */
class TendrilAnimSet(val rig: TendrilRig, val rise: TendrilClip, val up: List<TendrilClip>, val leave: TendrilClip) {
    init {
        require(up.isNotEmpty() && up.all { it.loop }) { "The up phase needs looping clips" }
    }
}

internal const val MAX_TENDRIL_BONES = 32
private const val MAX_TENDRIL_KEYS = 4096
private const val TENDRIL_DIR = "/assets/enderkinesis/ygann_tendril/"

/** Read from the jar on both sides, so the server body and the drawn model use the same art. */
val YGANN_TENDRIL: TendrilAnimSet by lazy {
    val rig = parseRig(readJson("rig.json"))
    TendrilAnimSet(
        rig,
        parseClip(readJson("unfurl_rise.json"), rig),
        listOf("sweep_loop.json", "idle_spin.json", "idle_wave.json").map { parseClip(readJson(it), rig) },
        parseClip(readJson("curl_leave.json"), rig),
    )
}

private fun readJson(file: String): JsonObject {
    val stream = requireNotNull(TendrilAnimSet::class.java.getResourceAsStream(TENDRIL_DIR + file)) {
        "Missing tendril resource $file"
    }
    return InputStreamReader(stream, StandardCharsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
}

private fun JsonElement.doubles(n: Int): DoubleArray {
    val a = asJsonArray
    require(a.size() == n) { "Expected $n numbers, got ${a.size()}" }
    return DoubleArray(n) { a[it].asDouble }
}

private fun parseRig(json: JsonObject): TendrilRig {
    val bonesJson = json.getAsJsonArray("bones")
    require(bonesJson.size() in 1..MAX_TENDRIL_BONES) { "A tendril rig needs 1..$MAX_TENDRIL_BONES bones" }
    val names = ArrayList<String>(bonesJson.size())
    val bones = ArrayList<TendrilBone>(bonesJson.size())
    for (e in bonesJson) {
        val o = e.asJsonObject
        val name = o.get("name").asString
        val parentName = o.get("parent")?.takeUnless { it.isJsonNull }?.asString
        val parent = if (parentName == null) -1 else names.indexOf(parentName)
        require(parentName == null || parent >= 0) { "Bone $name must come after its parent $parentName" }
        require((parent < 0) == bones.isEmpty()) { "Only the first bone is the root" }
        val uv = o.get("uv").doubles(2)
        bones.add(
            TendrilBone(name, parent, o.get("offset").doubles(3), o.get("from").doubles(3), o.get("size").doubles(3),
                uv[0].toInt(), uv[1].toInt()),
        )
        names.add(name)
    }
    val rest = json.getAsJsonArray("rest_poses")?.map { pose ->
        val angles = DoubleArray(bones.size * 3)
        for ((name, value) in pose.asJsonObject.entrySet()) {
            val b = names.indexOf(name)
            require(b >= 0) { "Rest pose names unknown bone $name" }
            value.doubles(3).copyInto(angles, b * 3)
        }
        angles
    } ?: emptyList()
    val size = json.get("texture_size").doubles(2)
    val height = json.get("reference_height_px").asDouble
    require(height > 0.0) { "reference_height_px must be positive" }
    return TendrilRig(
        json.get("texture").asString, json.get("emissive_texture")?.asString, size[0].toInt(), size[1].toInt(), height, bones,
        rest.ifEmpty { listOf(DoubleArray(bones.size * 3)) },
    )
}

private fun parseTracks(json: JsonObject?, rig: TendrilRig): Array<DoubleArray?> {
    val tracks = arrayOfNulls<DoubleArray>(rig.bones.size)
    if (json == null) return tracks
    for ((name, value) in json.entrySet()) {
        val b = rig.bones.indexOfFirst { it.name == name }
        require(b >= 0) { "Clip names unknown bone $name" }
        val keys: JsonArray = value.asJsonArray
        require(keys.size() in 1..MAX_TENDRIL_KEYS) { "Bone $name needs 1..$MAX_TENDRIL_KEYS keys" }
        val k = DoubleArray(keys.size() * 4)
        for (i in 0 until keys.size()) keys[i].doubles(4).copyInto(k, i * 4)
        for (i in 1 until keys.size()) require(k[i * 4] >= k[(i - 1) * 4]) { "Keys of $name must be in time order" }
        tracks[b] = k
    }
    return tracks
}

private fun parseClip(json: JsonObject, rig: TendrilRig): TendrilClip {
    val length = json.get("length").asDouble
    require(length > 0.0) { "Clip length must be positive" }
    val markers = json.getAsJsonArray("markers")?.map { it.asDouble }?.toDoubleArray() ?: DoubleArray(0)
    return TendrilClip(
        length, json.get("loop")?.asBoolean ?: false, markers,
        parseTracks(json.getAsJsonObject("bones"), rig), parseTracks(json.getAsJsonObject("positions"), rig),
    )
}
