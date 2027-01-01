package app.unseen

import org.junit.Assert.assertEquals
import org.junit.Test

class AimTest {
    private fun check(x: Float, y: Float, p: Pair<Float, Float>) { assertEquals(x, p.first, 1e-5f); assertEquals(y, p.second, 1e-5f) }

    /** Back sensors are mounted a quarter turn round: the top of an upright phone is the sensor's left edge. */
    @Test fun backCamera() {
        check(.1f, .8f, Aim.toSensor(.2f, .1f, 90, 0, false))
        check(.2f, .1f, Aim.toSensor(.2f, .1f, 90, 90, false)) // phone on its side: picture and sensor agree
        check(.8f, .9f, Aim.toSensor(.2f, .1f, 90, 270, false))
        check(.5f, .5f, Aim.toSensor(.5f, .5f, 90, 0, false))
    }

    @Test fun selfieCameraIsMirrored() { check(.9f, .8f, Aim.toSensor(.2f, .1f, 270, 0, true)) }
}
