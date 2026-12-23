package me.hyperpods.bridge.protocol.transparency

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TransparencySettingsTest {
    @Test fun rejectsTruncatedAndNonFiniteBodies() {
        for (size in listOf(0, 49, 50, 99, 513)) rejected { TransparencySettings.decode(ByteArray(size)) }
        for (offset in 0 until 100 step 4) {
            val data = fixture()
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putFloat(offset, Float.NaN)
            rejected { TransparencySettings.decode(data) }
        }
    }

    @Test fun singleEarEditPreservesOtherEarEqAndUnknownTailByteForByte() {
        val data = fixture(117)
        for (index in 100 until data.size) data[index] = (index * 17).toByte()
        val result = TransparencySettings.decode(data).edited(TransparencyEdit.Tone(TransparencyEar.LEFT, .7f)).bytes()
        for (index in data.indices) if (index !in 40..43) assertEquals("byte $index", data[index], result[index])
        assertEquals(.7f, TransparencySettings.decode(result).tone(TransparencyEar.LEFT), 0f)
    }

    @Test fun valuesAreDefensiveCopiesAndDoNotRewriteBooleanEncodings() {
        val data = fixture()
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putFloat(92, .8f)
        val settings = TransparencySettings.decode(data)
        data[0] = 99
        val out = settings.bytes()
        out[0] = 77
        assertEquals(0.toByte(), settings.bytes()[0])
        val changed = settings.edited(TransparencyEdit.NoiseReduction(TransparencyEar.LEFT, .5f)).bytes()
        assertArrayEquals(settings.bytes().copyOfRange(52, 100), changed.copyOfRange(52, 100))
    }

    @Test fun amplificationKeepsBalanceAndBalanceKeepsMean() {
        val initial = TransparencySettings.decode(fixture())
        assertEquals(.2f, initial.balance, .00001f)
        val louder = initial.edited(TransparencyEdit.Amplification(.6f))
        assertEquals(initial.balance, louder.balance, .00001f)
        assertEquals(.4f, louder.leftAmplification, .00001f)
        assertEquals(.8f, louder.rightAmplification, .00001f)
        val shifted = louder.edited(TransparencyEdit.Balance(-.3f))
        assertEquals(louder.amplification, shifted.amplification, .00001f)
        assertEquals(.9f, shifted.leftAmplification, .00001f)
        assertEquals(.3f, shifted.rightAmplification, .00001f)
    }

    @Test fun editsNeverSilentlyClipAnotherCoordinate() {
        val initial = TransparencySettings.decode(fixture())
        rejected { initial.edited(TransparencyEdit.Amplification(.9f)) }
        rejected { initial.edited(TransparencyEdit.Tone(TransparencyEar.RIGHT, Float.POSITIVE_INFINITY)) }
        rejected { initial.edited(TransparencyEdit.NoiseReduction(TransparencyEar.RIGHT, -.1f)) }
    }

    @Test fun readbackMustMatchTheRequestedCoordinates() {
        val initial = TransparencySettings.decode(fixture())
        val edit = TransparencyEdit.Tone(TransparencyEar.RIGHT, .6f)
        val request = initial.edited(edit)
        assertFalse(initial.confirms(edit, request))
        assertTrue(request.edited(TransparencyEdit.ConversationBoost(TransparencyEar.LEFT, true)).confirms(edit, request))
    }

    companion object {
        fun fixture(size: Int = 108): ByteArray = ByteArray(size).also {
            val value = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
            value.putFloat(0, 1f)
            value.putFloat(36, -.2f)
            value.putFloat(84, .2f)
            value.putFloat(40, -.3f)
            value.putFloat(88, .4f)
            value.putFloat(48, .2f)
            value.putFloat(96, .7f)
        }
        private fun rejected(action: () -> Unit) {
            try { action(); fail("Invalid settings accepted") } catch (_: IllegalArgumentException) { }
        }
    }
}
