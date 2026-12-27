package org.shipwrights.enderkinesis.entity

import java.util.Random
import java.util.UUID
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.MutableComponent
import net.minecraft.server.level.ServerLevel

private const val MAX_ECHO_WORDS = 64
private const val MIN_INNER_LENGTH = 4

// Cumulative shares of the words with letters: swap, drop, double, one obfuscated letter, the whole word in SGA.
private const val SWAP_SHARE = 0.15f
private const val DROP_SHARE = 0.25f
private const val DOUBLE_SHARE = 0.35f
private const val OBFUSCATE_SHARE = 0.45f
private const val SGA_SHARE = 0.52f
private const val WORD_SWAP_SHARE = 0.15f

/** How one part of an echo is drawn. */
enum class EchoLook { PLAIN, OBFUSCATED, SGA }

class EchoPart(val text: String, val look: EchoLook)

/**
 * Says one recorded line of [owner], corrupted, as chat from [name] to every player online. False when nobody is
 * online or no line is kept, so the caller looks again soon.
 */
internal fun NameEaterEntity.echoEatenLine(level: ServerLevel, owner: UUID, name: Component): Boolean {
    val server = level.server
    val lines = EatenNameData.get(server).book.lines(owner)
    val players = server.playerList.players
    if (lines.isEmpty() || players.isEmpty()) return false
    val text = corruptEcho(lines[random.nextInt(lines.size)]).toComponent()
    server.playerList.broadcastSystemMessage(Component.translatable("chat.type.text", name.copy(), text), false)
    return true
}

/**
 * The same corruption of [line] each time. Some words get two inner letters swapped, an inner letter dropped, a
 * letter doubled, one letter obfuscated, or turn into SGA glyphs; neighbour words now and then change places. The
 * rest stays, so the line is readable but wrong.
 */
fun corruptEcho(line: String): List<EchoPart> {
    val rng = Random(line.hashCode().toLong())
    val words = line.trim().split(' ').filter { it.isNotEmpty() }.take(MAX_ECHO_WORDS).toMutableList()
    var i = 0
    while (i < words.size - 1) {
        if (rng.nextFloat() < WORD_SWAP_SHARE) {
            val a = words[i]
            words[i] = words[i + 1]
            words[i + 1] = a
            i += 2
        } else {
            i++
        }
    }
    val out = ArrayList<EchoPart>(words.size * 2)
    for ((index, word) in words.withIndex()) {
        if (index > 0) out.add(EchoPart(" ", EchoLook.PLAIN))
        corruptWord(word, rng, out)
    }
    return out
}

/** The plain text of an echo, with the glyph parts as their letters. */
fun List<EchoPart>.plainText(): String = joinToString("") { it.text }

private fun corruptWord(word: String, rng: Random, out: MutableList<EchoPart>) {
    if (!word.any(Char::isLetter)) {
        out.add(EchoPart(word, EchoLook.PLAIN))
        return
    }
    val roll = rng.nextFloat()
    when {
        roll < SWAP_SHARE -> out.add(EchoPart(swapInner(word, rng), EchoLook.PLAIN))
        roll < DROP_SHARE -> out.add(EchoPart(dropInner(word, rng), EchoLook.PLAIN))
        roll < DOUBLE_SHARE -> out.add(EchoPart(doubleLetter(word, rng), EchoLook.PLAIN))
        roll < OBFUSCATE_SHARE -> obfuscateLetter(word, rng, out)
        roll < SGA_SHARE -> out.add(EchoPart(word, EchoLook.SGA))
        else -> out.add(EchoPart(word, EchoLook.PLAIN))
    }
}

/** Two neighbour letters swapped, never the first or the last, so the word shape stays. */
private fun swapInner(word: String, rng: Random): String {
    if (word.length < MIN_INNER_LENGTH) return word
    val at = 1 + rng.nextInt(word.length - MIN_INNER_LENGTH + 1)
    val chars = word.toCharArray()
    val a = chars[at]
    chars[at] = chars[at + 1]
    chars[at + 1] = a
    return String(chars)
}

private fun dropInner(word: String, rng: Random): String {
    if (word.length < MIN_INNER_LENGTH) return word
    val at = 1 + rng.nextInt(word.length - 2)
    return word.removeRange(at, at + 1)
}

private fun doubleLetter(word: String, rng: Random): String {
    val at = rng.nextInt(word.length)
    return word.substring(0, at + 1) + word.substring(at)
}

private fun obfuscateLetter(word: String, rng: Random, out: MutableList<EchoPart>) {
    val at = rng.nextInt(word.length)
    if (at > 0) out.add(EchoPart(word.substring(0, at), EchoLook.PLAIN))
    out.add(EchoPart(word.substring(at, at + 1), EchoLook.OBFUSCATED))
    if (at + 1 < word.length) out.add(EchoPart(word.substring(at + 1), EchoLook.PLAIN))
}

private val SGA_FONT = NAME_EATER_FONTS.getValue("sga")

private fun List<EchoPart>.toComponent(): MutableComponent {
    val out = Component.empty()
    for (part in this) {
        val text = Component.literal(part.text)
        when (part.look) {
            EchoLook.PLAIN -> Unit
            EchoLook.OBFUSCATED -> text.withStyle(ChatFormatting.OBFUSCATED)
            EchoLook.SGA -> text.withStyle { it.withFont(SGA_FONT) }
        }
        out.append(text)
    }
    return out
}
