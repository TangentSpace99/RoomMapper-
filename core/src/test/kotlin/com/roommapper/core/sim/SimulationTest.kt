package com.roommapper.core.sim

import kotlin.test.*

/**
 * Virtual-house simulation: random houses (rect / L-shaped, doors incl. closed leaves, windows with glass dropout,
 * furniture) -> emulated ARCore depth stream (texture-dependent holes, range noise, flying pixels) along a
 * guided scan path with VIO drift + loop-closure -> SubmapStore/DepthFusion -> RoomAnalyzer -> scored against ground truth.
 * SIM_HOUSES=N sets the batch size (default 16).
 */
class SimulationTest {
    private val n = (System.getenv("SIM_HOUSES") ?: "16").toInt()

    private fun batch(cfg: SimConfig): List<Metrics> = (1..n).map { Score.evaluate(Pipeline.run(HouseGen.generate(it.toLong()), cfg)) }
    private fun Metrics.openDoorRecallInput() = doorTp to doorGtOpen

    @Test fun houseGeneratorIsSane() {
        val h = HouseGen.generate(3)
        assertTrue(h.boxes.size > 10 && h.area > 5.0)
        val z = Renderer.render(h, Cam(), PoseState(com.roommapper.core.Vec3(h.poly[0].x + 1.0, 1.4, h.poly[0].z + 1.0), 0.5, 0.0)).z
        assertTrue(z.count { !it.isNaN() } > 0.9 * z.size)
    }

    @Test fun report() {
        val ideal = batch(SimConfig(drift = false))
        val drift = batch(SimConfig())
        val naive = batch(SimConfig(loopClosure = false))
        val mono = batch(SimConfig(mono = true))
        println("SIMREPORT\n" + Score.report("ideal poses", ideal) + Score.report("VIO drift + loop closure (default)", drift) +
            Score.report("VIO drift, no submaps / no loop closure", naive) + Score.report("drift + loop closure + learned-depth fill", mono))
        // aggregate regression gates on the default configuration
        val f = drift.filter { it.found }
        assertEquals(n, f.size, "room found in every house")
        assertTrue(drift.count { it.closed } >= 0.9 * n, "outline closed")
        assertTrue(f.map { it.areaErr }.sorted()[f.size / 2] < 0.03, "median area error < 3%")
        assertTrue(drift.sumOf { it.winTp } >= 0.8 * drift.sumOf { it.winGt }, "window recall")
        assertTrue(drift.sumOf { it.objTp } >= 0.85 * drift.sumOf { it.objGt }, "object recall")
    }
}
