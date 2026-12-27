package org.shipwrights.enderkinesis.gametest

import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import org.shipwrights.enderkinesis.compat.kelvin.KelvinCompat

private const val BAY = "enderkinesis_gametest:kelvin_bay"
private const val RUN_TICKS = 200
private const val SHORT_TICKS = 100
private const val TIMEOUT = 600
private const val PROBE_TICKS = 40

/**
 * The Gas Vent as a Kelvin node. Each test passes at once when Kelvin is not in the run; this
 * class names no Kelvin type, so it loads without Kelvin.
 */
class KelvinVentGameTest {

    @GameTest(template = BAY, timeoutTicks = TIMEOUT)
    fun ductFeedsTheJetAndKeepsMass(helper: GameTestHelper) = withKelvin(helper) { KelvinVentChecks(helper).ductToField(RUN_TICKS) }

    @GameTest(template = BAY, timeoutTicks = TIMEOUT)
    fun intakeFillsTheDuctAndKeepsMass(helper: GameTestHelper) = withKelvin(helper) { KelvinVentChecks(helper).fieldToDuct(RUN_TICKS) }

    @GameTest(template = BAY, timeoutTicks = TIMEOUT)
    fun fullNetworkStopsTheIntake(helper: GameTestHelper) = withKelvin(helper) { KelvinVentChecks(helper).fullNetwork(SHORT_TICKS) }

    @GameTest(template = BAY, timeoutTicks = TIMEOUT)
    fun foreignGasGoesToTheAir(helper: GameTestHelper) = withKelvin(helper) { KelvinVentChecks(helper).foreignGas(SHORT_TICKS) }

    @GameTest(template = BAY, timeoutTicks = TIMEOUT)
    fun reloadKeepsTheLiveNode(helper: GameTestHelper) = withKelvin(helper) { KelvinVentChecks(helper).reload() }

    @GameTest(template = BAY, timeoutTicks = TIMEOUT)
    fun scaledShipVentKeepsMass(helper: GameTestHelper) = withKelvin(helper) { KelvinVentChecks(helper).scaledShip(SHORT_TICKS) }

    @GameTest(template = BAY, timeoutTicks = TIMEOUT)
    fun sackFeedProbe(helper: GameTestHelper) = withKelvin(helper) { KelvinVentChecks(helper).sackFeedProbe(PROBE_TICKS) }

    @GameTest(template = BAY, timeoutTicks = TIMEOUT)
    fun breakReturnsNodeGas(helper: GameTestHelper) = withKelvin(helper) { KelvinVentChecks(helper).breakVent() }

    private inline fun withKelvin(helper: GameTestHelper, run: () -> Unit) {
        if (KelvinCompat.ACTIVE) run() else helper.succeed()
    }
}
