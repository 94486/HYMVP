package com.hymvp.player.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadPlanPolicyTest {
    @Test
    fun sixCoreSenseVoiceCpuMtBalancesAsrAndTranslation() {
        val plan = ThreadPlanPolicy.compute(
            6, AsrEngineType.SENSEVOICE, translationActive = true, hasMt = true, mtOnNpu = false,
        )
        assertEquals(2, plan.asrThreads)
        assertEquals(2, plan.mtThreads)
        assertEquals(2, plan.uiReserve)
        assertEquals(4, plan.activeCpuThreads)
        assertEquals(6, plan.plannedCores)
    }

    @Test
    fun sixCoreSenseVoiceHtpMtGivesTheExtraThreadToAsr() {
        val plan = ThreadPlanPolicy.compute(
            6, AsrEngineType.SENSEVOICE, translationActive = true, hasMt = true, mtOnNpu = true,
        )
        assertEquals(3, plan.asrThreads)
        assertEquals(1, plan.mtThreads)
        assertEquals(4, plan.activeCpuThreads)
        assertEquals(6, plan.plannedCores)
    }

    @Test
    fun sixCoreParakeetCpuAndQnnStayInsideTheSameBudget() {
        val cpu = ThreadPlanPolicy.compute(
            6, AsrEngineType.PARAKEET, translationActive = true, hasMt = true, mtOnNpu = false,
        )
        assertEquals(2, cpu.asrThreads)
        assertEquals(2, cpu.mtThreads)
        assertEquals(4, cpu.activeCpuThreads)

        val htp = ThreadPlanPolicy.compute(
            6, AsrEngineType.PARAKEET, translationActive = true, hasMt = true, mtOnNpu = true,
        )
        assertEquals(3, htp.asrThreads)
        assertEquals(1, htp.mtThreads)
        assertEquals(4, htp.activeCpuThreads)

        val qnn = ThreadPlanPolicy.compute(
            6, AsrEngineType.PARAKEET_QNN, translationActive = true, hasMt = true, mtOnNpu = false,
        )
        assertEquals(2, qnn.asrThreads)
        assertEquals(2, qnn.mtThreads)
        assertEquals(4, qnn.activeCpuThreads)
    }

    @Test
    fun eightCoreSenseVoiceUsesFourAsrAndTwoMtThreads() {
        val plan = ThreadPlanPolicy.compute(
            8, AsrEngineType.SENSEVOICE, translationActive = true, hasMt = true, mtOnNpu = false,
        )
        assertEquals(4, plan.asrThreads)
        assertEquals(2, plan.mtThreads)
        assertEquals(2, plan.uiReserve)
        assertEquals(6, plan.activeCpuThreads)
        assertEquals(8, plan.plannedCores)
    }

    @Test
    fun eightCoreParakeetCpuKeepsFourThreadsWithTwoMtThreads() {
        val plan = ThreadPlanPolicy.compute(
            8, AsrEngineType.PARAKEET, translationActive = true, hasMt = true, mtOnNpu = false,
        )
        assertEquals(4, plan.asrThreads)
        assertEquals(2, plan.mtThreads)
        assertEquals(6, plan.activeCpuThreads)
        assertEquals(8, plan.plannedCores)
    }

    @Test
    fun eightCoreHtpMtLeavesOneSpareCoreWithoutStarvingAsr() {
        val plan = ThreadPlanPolicy.compute(
            8, AsrEngineType.SENSEVOICE, translationActive = true, hasMt = true, mtOnNpu = true,
        )
        assertEquals(4, plan.asrThreads)
        assertEquals(1, plan.mtThreads)
        assertEquals(5, plan.activeCpuThreads)
        assertEquals(7, plan.plannedCores)
    }

    @Test
    fun translationOffReleasesMtBudgetBackToAsr() {
        val six = ThreadPlanPolicy.compute(
            6, AsrEngineType.SENSEVOICE, translationActive = false, hasMt = true, mtOnNpu = false,
        )
        assertEquals(0, six.mtThreads)
        assertEquals(4, six.asrThreads)
        assertEquals(4, six.activeCpuThreads)

        val eight = ThreadPlanPolicy.compute(
            8, AsrEngineType.PARAKEET, translationActive = false, hasMt = true, mtOnNpu = false,
        )
        assertEquals(0, eight.mtThreads)
        assertEquals(6, eight.asrThreads)
        assertEquals(6, eight.activeCpuThreads)
    }

    @Test
    fun fourCoreDeviceKeepsOneUiCoreAndTwoAsrThreads() {
        val plan = ThreadPlanPolicy.compute(
            4, AsrEngineType.SENSEVOICE, translationActive = true, hasMt = true, mtOnNpu = false,
        )
        assertEquals(2, plan.asrThreads)
        assertEquals(1, plan.mtThreads)
        assertEquals(1, plan.uiReserve)
        assertEquals(3, plan.activeCpuThreads)
        assertEquals(4, plan.plannedCores)
    }

    @Test
    fun policyNeverOversubscribesVisibleCores() {
        for (cores in 2..12) {
            for (type in AsrEngineType.values()) {
                for (active in listOf(false, true)) {
                    for (mtOnNpu in listOf(false, true)) {
                        val plan = ThreadPlanPolicy.compute(cores, type, active, hasMt = true, mtOnNpu = mtOnNpu)
                        assertTrue("asr >= 1", plan.asrThreads >= 1)
                        assertTrue("mt >= 0", plan.mtThreads >= 0)
                        assertTrue(
                            "cores=$cores type=$type active=$active npu=$mtOnNpu active=${plan.activeCpuThreads}",
                            plan.activeCpuThreads <= cores - plan.uiReserve,
                        )
                        assertTrue("plannedCores <= cores", plan.plannedCores <= cores)
                    }
                }
            }
        }
    }
}