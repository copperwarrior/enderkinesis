package org.shipwrights.enderkinesis.body

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import net.minecraft.core.BlockPos
import org.joml.Quaterniond
import org.joml.Vector3d

class GreatChainCodecTest : FunSpec({

    val a = GreatChainAnchorRef(NO_SHIP, BlockPos(1, 2, 3))
    val b = GreatChainAnchorRef(7L, BlockPos(4, 5, 6))

    fun hold(chain: Long, index: Int, count: Int, key: String = "unit") = GreatChainLinkHold(chain, index, count, a, b, key)

    test("the chain key comes from the anchors, so it is the same after a reload") {
        chainUnitKey(a, b) shouldBe chainUnitKey(GreatChainAnchorRef(NO_SHIP, BlockPos(1, 2, 3)), GreatChainAnchorRef(7L, BlockPos(4, 5, 6)))
        chainUnitKey(a, b) shouldNotBe chainUnitKey(a, null)
    }

    test("a whole stored chain is one piece in link order with both anchors") {
        val links = listOf(HeldLink(12, hold(100, 2, 3)), HeldLink(10, hold(100, 0, 3)), HeldLink(11, hold(100, 1, 3)))
        val pieces = chainPiecesOf(links)
        pieces.size shouldBe 1
        pieces[0].ids.toList() shouldBe listOf(10L, 11L, 12L)
        pieces[0].anchorA shouldBe a
        pieces[0].anchorB shouldBe b
        pieces[0].unitKey shouldBe "unit"
    }

    test("a missing link splits the chain, and each run keeps only the anchor it reaches") {
        val links = listOf(HeldLink(10, hold(100, 0, 4)), HeldLink(11, hold(100, 1, 4)), HeldLink(13, hold(100, 3, 4)))
        val pieces = chainPiecesOf(links).sortedBy { it.ids[0] }
        pieces.size shouldBe 2
        pieces[0].ids.toList() shouldBe listOf(10L, 11L)
        pieces[0].anchorA shouldBe a
        pieces[0].anchorB shouldBe null
        pieces[1].ids.toList() shouldBe listOf(13L)
        pieces[1].anchorA shouldBe null
        pieces[1].anchorB shouldBe b
    }

    test("two chains rebuild apart, and an unreadable or mismatched hold is dropped") {
        val links = listOf(
            HeldLink(10, hold(100, 0, 1, "x")), HeldLink(20, hold(200, 0, 2, "y")), HeldLink(21, hold(200, 1, 2, "y")),
            HeldLink(22, hold(200, 1, 5, "y")), HeldLink(30, GreatChainLinkHold.forStaple()),
        )
        val pieces = chainPiecesOf(links).associateBy { it.unitKey }
        pieces.size shouldBe 2
        pieces.getValue("x").ids.toList() shouldBe listOf(10L)
        pieces.getValue("y").ids.toList() shouldBe listOf(20L, 21L)
    }

    test("the link hold keeps its unit key through the saved bytes") {
        val back = GreatChainLinkHold.fromBytes(hold(100, 1, 3, "ygann_fragment:5").saveBytes())
        GreatChainLinkHold.isReadable(back) shouldBe true
        back.unitKey shouldBe "ygann_fragment:5"
        back.index shouldBe 1
        back.anchorB shouldBe b
        GreatChainLinkHold.isReadable(GreatChainLinkHold.fromBytes(ByteArray(3))) shouldBe false
    }

    test("the concretion hold keeps its keys and pose through the saved bytes") {
        val hold = MundaneConcretionHold().apply {
            hostShipId = 9L
            anyHost = true
            inHost.set(1.5, 2.5, 3.5)
            inHostRot.set(Quaterniond().rotationY(0.3))
            unitKey = "ygann_fragment:5"
        }
        val back = MundaneConcretionHold.fromBytes(hold.saveBytes())
        back.hostShipId shouldBe 9L
        back.anyHost shouldBe true
        back.selfKey shouldBe hold.selfKey
        back.unitKey shouldBe "ygann_fragment:5"
        back.inHost.distance(Vector3d(1.5, 2.5, 3.5)) shouldBe 0.0
        MundaneConcretionHold.fromBytes(ByteArray(0)).free shouldBe true
    }
})
