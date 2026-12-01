package org.mobileharness.app.diagnostic

import kotlinx.coroutines.runBlocking
import org.mobileharness.app.core.GuiContext
import org.mobileharness.app.core.ModelGateway
import org.mobileharness.app.core.PlannerContext

/**
 * Blocking compatibility for historical diagnostics only. Preparation still uses the production
 * suspend/worker path and sends no HTTP request. Caller-thread CPU timings are not equivalent to
 * the retired synchronous implementation; historical performance uses its frozen APK/source.
 */
fun ModelGateway.preflightGui(context: GuiContext) { runBlocking { prepareGui(context) } }

fun ModelGateway.preflightPlanner(context: PlannerContext) { runBlocking { preparePlanner(context) } }
