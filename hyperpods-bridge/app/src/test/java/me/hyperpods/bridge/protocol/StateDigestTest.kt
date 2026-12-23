package me.hyperpods.bridge.protocol

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 一行状态快照的字段必须一个不少 —— 少一个字段就是"出问题时看不到它"，
 * 这类静默丢信息正是这个项目反复踩过的坑（基线漂移那轮就是看不见内部旗标）。
 */
class StateDigestTest {

    private val media = MediaState(
        musicActive = true,
        lastKnownActive = false,
        pausedForOtherDevice = true,
        recentlyLostOwnership = true,
        pausedWhileTakingOver = false,
        pendingReclaim = true,
        notBeforeInMs = 1200L,
        deadlineInMs = 4800L,
    )

    private val digest = StateDigest(
        reason = "yield",
        connected = true,
        controlReady = true,
        multiDevice = true,
        peerHoldsAudio = true,
        listeningMode = 3,
        earWorn = "L=in R=out",
        media = media,
    )

    @Test
    fun everyFieldAppearsInTheLine() {
        val line = digest.format()
        listOf(
            "reason=yield",
            "connected=true",
            "controlReady=true",
            "multiDevice=true",
            "peerHolds=true",
            "mode=3",
            "ear=L=in R=out",
            "music=true",
            "lastKnown=false",
            "pausedForOther=true",
            "recentlyLost=true",
            "takingOver=false",
            "pendingReclaim=true",
            "notBeforeIn=1200ms",
            "deadlineIn=4800ms",
        ).forEach { assertTrue("缺少字段：$it\n实际：$line", line.contains(it)) }
    }

    @Test
    fun nullLastKnownRendersAsNullNotFalse() {
        val line = digest.copy(media = media.copy(lastKnownActive = null)).format()
        assertTrue("未知态不能冒充 false：$line", line.contains("lastKnown=null"))
    }

    @Test
    fun unknownStatesStayReadable() {
        val line = digest.copy(
            connected = false,
            controlReady = false,
            multiDevice = false,
            peerHoldsAudio = false,
            listeningMode = -1,
            earWorn = "L=out R=out",
        ).format()
        assertTrue("快照必须是一行：$line", !line.contains("\n"))
        assertTrue(line.contains("connected=false"))
        assertTrue(line.contains("mode=-1"))
        assertTrue(line.contains("ear=L=out R=out"))
    }
}
