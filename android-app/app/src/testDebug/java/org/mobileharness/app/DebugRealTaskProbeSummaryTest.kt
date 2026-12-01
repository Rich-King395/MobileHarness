package org.mobileharness.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class DebugRealTaskProbeSummaryTest {
    @Test fun completionClaimAndFailureStaySeparateFromIndependentTaskSuccess() {
        assertEquals("MODEL_DECLARED_COMPLETE", debugRealTaskTerminalReason("模型判断结束；结果待独立确认"))
        assertEquals("MODEL_UNABLE", debugRealTaskTerminalReason("模型无法继续"))
        assertEquals("BUDGET", debugRealTaskTerminalReason("已用完 GUI 额度"))
        assertEquals("DEVICE_OR_MODEL_ERROR", debugRealTaskTerminalReason("任务因运行错误结束（TRANSPORT_ERROR）"))
        assertEquals("UNKNOWN", debugRealTaskTerminalReason("private provider message"))
        assertEquals("UNKNOWN", debugRealTaskTerminalReason("任务因运行错误结束（PRIVATE_PROVIDER_BODY）"))
    }

    @Test fun oracleNormalizationDoesNotAcceptFormulaPreviewOrOtherResult() {
        assertTrue(debugRealTaskFinal420("\u2066420\u2069\n"))
        assertFalse(debugRealTaskFinal420("(23+47)*6=420"))
        assertFalse(debugRealTaskFinal420("420.1"))
        assertFalse(debugRealTaskFinal420(null))
        assertTrue(debugRealTaskStopwatchLabel("STOPWATCH"))
        assertTrue(debugRealTaskStopwatchLabel("秒表"))
        assertFalse(debugRealTaskStopwatchLabel("Clock"))
    }
}
