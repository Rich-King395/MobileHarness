package org.mobileharness.app.measurement

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.mobileharness.app.storage.ExperimentAnalysis
import org.mobileharness.app.storage.MinimalAudit

class DeploymentAuditHealthTest {
    private fun row(errors: List<ExperimentAnalysis.ErrorCount>) = MinimalAudit.SessionSummary(
        "PRIVATE_SESSION_MARKER", true, "runtime_failure", 3, 0, 30, true,
        analysis = ExperimentAnalysis.fromRecords(emptyList()).copy(
            guiCalls = ExperimentAnalysis.CallMetrics(started = 3, failed = 3), errors = errors,
            versions = ExperimentAnalysis.Versions(guiProfileId = "PRIVATE_PROFILE_MARKER")),
    )

    @Test fun failedNetworkCallsAreVisibleWithoutSessionProfilesOrTaskContent() {
        val value = row(listOf(ExperimentAnalysis.ErrorCount("MODEL", "TRANSPORT_ERROR", "DNS_FAILURE", 3)))
        val raw = DeploymentAuditHealth.encode(listOf(value)) { id ->
            assertEquals("PRIVATE_SESSION_MARKER", id)
            JSONObject().put("event", "action").put("data", JSONObject()
                .put("action_type", "launch_app").put("result", "completed")
                .put("task", "PRIVATE_TASK_MARKER")).toString()
        }
        assertFalse(raw.contains("PRIVATE_"))
        val record = JSONObject(raw).getJSONArray("rows").getJSONObject(0)
        assertEquals("runtime_failure", record.getString("reason"))
        assertEquals(0, record.getInt("gui_valid")); assertEquals(3, record.getInt("gui_failed"))
        assertEquals("DNS_FAILURE", record.getJSONArray("errors").getJSONObject(0).getString("detail"))
        assertEquals(1, record.getJSONObject("action_counts").getInt("launch_app"))
    }

    @Test fun projectionDropsUnknownErrorsAndArbitraryDetailStringsAndBoundsRows() {
        val value = row(listOf(
            ExperimentAnalysis.ErrorCount("MODEL", "API_ERROR", "HTTP_503", 1),
            ExperimentAnalysis.ErrorCount("MODEL", "TRANSPORT_ERROR", "PRIVATE_DETAIL_MARKER", 1),
            ExperimentAnalysis.ErrorCount("PRIVATE_CATEGORY", "PRIVATE_CODE", "PRIVATE_DETAIL", 1),
        ))
        val raw = DeploymentAuditHealth.encode(List(70) { value })
        assertFalse(raw.contains("PRIVATE_"))
        val rows = JSONObject(raw).getJSONArray("rows")
        assertEquals(64, rows.length())
        val errors = rows.getJSONObject(0).getJSONArray("errors")
        assertEquals(2, errors.length()); assertEquals("HTTP_503", errors.getJSONObject(0).getString("detail"))
        assertTrue(errors.getJSONObject(1).isNull("detail"))
    }

    @Test fun pagesCoverRecordsPast64And128WithoutChangingLegacyProjection() {
        val input = List(145) { index -> row(emptyList()).copy(id = "PRIVATE_SESSION_$index") }
        val requested = mutableListOf<String>()
        val pages = listOf(0, 64, 128).map { offset ->
            DeploymentAuditHealth.encodePage(input, offset) { id -> requested += id; "" }
        }
        assertEquals(listOf(64, 64, 17), pages.map { JSONObject(it.json).getJSONArray("rows").length() })
        assertTrue(pages.all { it.total == input.size })
        assertEquals(input.map { it.id }, requested)
        assertEquals(64, JSONObject(DeploymentAuditHealth.encode(input)).getJSONArray("rows").length())
        pages.forEach { page ->
            assertFalse(page.json.contains("PRIVATE_"))
            val parsed = JSONObject(page.json)
            assertEquals(setOf("schema", "scope", "rows"), parsed.keys().asSequence().toSet())
            assertEquals("0.16.0-DEPLOYMENT-AUDIT-HEALTH", parsed.getString("schema"))
            assertEquals("OWN_CONTENT_FREE_RECORD_HEALTH", parsed.getString("scope"))
            assertEquals(1, parsed.getJSONArray("rows").getJSONObject(0).getInt("ordinal"))
        }
    }

    @Test fun pageOffsetsAreCanonicalBoundedAsciiIntegers() {
        assertEquals(0, DeploymentAuditHealth.pageOffset("0"))
        assertEquals(64, DeploymentAuditHealth.pageOffset("64"))
        assertEquals(1_000_000, DeploymentAuditHealth.pageOffset("1000000"))
        listOf(null, "", "00", "01", "+1", "-1", " 1", "1 ", "1.0", "1e2", "١", "1000001",
            "999999999999999999", "PRIVATE_OFFSET").forEach { offset ->
            assertNull(DeploymentAuditHealth.pageOffset(offset))
        }
    }

    @Test fun emptyAndPastEndPagesHaveNoMetadataReads() {
        val input = List(129) { row(emptyList()) }
        val metadata: (String) -> String = { fail("Out-of-range page read metadata"); "" }
        for (offset in listOf(129, 130, 1_000_000)) {
            val page = DeploymentAuditHealth.encodePage(input, offset, metadata)
            assertEquals(129, page.total)
            assertEquals(0, JSONObject(page.json).getJSONArray("rows").length())
        }
        val empty = DeploymentAuditHealth.encodePage(emptyList(), 0, metadata)
        assertEquals(0, empty.total)
        assertEquals(0, JSONObject(empty.json).getJSONArray("rows").length())
    }

    @Test fun onlyRequestedPageCanReachMetadataCallbackAndSecretsAreRemoved() {
        val input = List(130) { index -> row(listOf(
            ExperimentAnalysis.ErrorCount("MODEL", "API_ERROR", "PRIVATE_ERROR", 1),
            ExperimentAnalysis.ErrorCount("PRIVATE_CATEGORY", "PRIVATE_CODE", "PRIVATE_ERROR", 1),
        )).copy(id = "PRIVATE_SESSION_$index") }
        val requested = mutableListOf<String>()
        val page = DeploymentAuditHealth.encodePage(input, 64) { id ->
            requested += id
            """{"event":"action","data":{"action_type":"tap","result":"completed","key":"PRIVATE_KEY","task":"PRIVATE_TASK"}}"""
        }
        assertEquals(input.subList(64, 128).map { it.id }, requested)
        assertFalse(page.json.contains("PRIVATE_"))
        val first = JSONObject(page.json).getJSONArray("rows").getJSONObject(0)
        assertEquals(1, first.getJSONObject("action_counts").getInt("tap"))
        assertEquals(1, first.getJSONArray("errors").length())
        assertTrue(first.getJSONArray("errors").getJSONObject(0).isNull("detail"))
    }

    @Test fun invalidDirectPageOffsetsFailBeforeMetadataRead() {
        for (offset in listOf(-1, 1_000_001, Int.MAX_VALUE)) {
            try {
                DeploymentAuditHealth.encodePage(listOf(row(emptyList())), offset) {
                    fail("Invalid offset read metadata"); ""
                }
                fail("Invalid offset accepted")
            } catch (expected: IllegalArgumentException) {
                assertEquals("INVALID_PAGE_OFFSET", expected.message)
            }
        }
    }
}
