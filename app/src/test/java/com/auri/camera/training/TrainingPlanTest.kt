package com.auri.camera.training

import com.auri.camera.camera.Exposure
import com.auri.camera.camera.SensorLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TrainingPlanTest {
    private val phone = SensorLimits(50f, 12800f, 1e-5, 30.0)

    @Test
    fun allFramesGetTheSameLight() {
        for (live in listOf(Exposure(1.0 / 2000, 50f), Exposure(1.0 / 120, 100f), Exposure(1.0 / 25, 800f), Exposure(1.0 / 15, 6400f), Exposure(0.1, 12800f))) {
            val p = TrainingPlan.of(live, phone)
            assertEquals("$live", TrainingPlan.BURST, p.noisy[0].frames)
            assertTrue("$live", p.noisy.size in 1..3)
            for (x in p.noisy.map { it.exposure }) {
                assertEquals("$live", 1.0, x.product / p.clean.product, 1e-3)
                assertTrue("$live $x", x.iso >= p.clean.iso * 2 && x.iso <= phone.maxIso && x.sec >= phone.minSec)
            }
            assertTrue("$live", p.clean.sec <= 1.0)
        }
    }

    @Test
    fun theBurstIsLikeARealPhoto() {
        val p = TrainingPlan.of(Exposure(1.0 / 25, 1600f), phone)
        assertEquals(1.0 / 25, p.noisy[0].exposure.sec, 1e-4)
        assertTrue(p.noisy.all { it.exposure.sec >= 0.005 })
    }

    @Test
    fun darkFramesCoverTheIsoRange() {
        assertEquals(12800f, TrainingPlan.dark(phone).last().iso)
        assertTrue(TrainingPlan.dark(phone).size <= 7)
    }

    @Test
    fun piecesKeepTheColourOrderAndFit() {
        for ((w, h) in listOf(4096 to 3072, 4080 to 3060, 1920 to 1440, 640 to 481)) {
            val g = Piece.grid(w, h)
            assertTrue("$w $h", g.isNotEmpty() && g.all { it.x % 2 == 0 && it.y % 2 == 0 && it.x >= 0 && it.y >= 0 && it.x + it.width <= w && it.y + it.height <= h })
        }
    }

    @Test
    fun picksDetailAndDarkAndLeavesOutWhatMoved() {
        val w = 4096
        val h = 1024
        // From the left: moving detail, still detail, dark, plain
        fun make(moved: Int) = ShortArray(w * h) {
            val x = it % w
            when (x / 1024) {
                0 -> if ((x + moved) / 40 % 2 == 0) 30000 else 8000
                1 -> if (x / 40 % 2 == 0) 30000 else 8000
                2 -> 4300
                else -> 20000
            }.toShort()
        }
        val picked = Piece.best(make(0), make(9), w, h, 4000f, 65000f).map { it.x / 1024 }
        assertEquals(1, picked[0])
        assertEquals(setOf(1, 2, 3), picked.toSet())
    }

    @Test
    fun averageKeepsFractions() {
        val a = FrameAverage(2, 1, 1023f)
        a.add { _, line -> line[0] = 100; line[1] = 1023 }
        a.add { _, line -> line[0] = 101; line[1] = 1023 }
        val mean = a.finish()
        assertEquals(64, a.scale)
        assertEquals(6432, mean[0].toInt())
        assertEquals(1023 * 64, mean[1].toInt() and 0xFFFF)
    }

    private fun picture(light: Float = 1f, shift: Int = 0, seed: Int): ShortArray {
        val r = Random(seed)
        return ShortArray(256 * 256) {
            val x = it % 256 + shift
            val v = 4000 + (if (x / 40 % 2 == 0) 20000 else 2000) * light + r.nextInt(-200, 200)
            v.toInt().toShort()
        }
    }

    @Test
    fun noticesMovementAndLightButNotNoise() {
        fun change(b: ShortArray) = SceneChange.between(picture(seed = 1), b, 256, 256, 4000f, 65000f)
        assertTrue(change(picture(seed = 2)).toString(), change(picture(seed = 2)).isStill)
        assertFalse(change(picture(shift = 3, seed = 2)).isStill)
        val lamp = change(picture(light = 1.2f, seed = 2))
        assertFalse(lamp.toString(), lamp.isStill)
    }
}
