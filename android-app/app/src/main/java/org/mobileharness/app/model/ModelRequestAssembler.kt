package org.mobileharness.app.model

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import org.mobileharness.app.core.GuiContext
import org.mobileharness.app.core.Phase
import org.mobileharness.app.core.PlannerContext
import org.mobileharness.app.core.RunFailure
import org.mobileharness.app.core.ScreenFrame
import org.mobileharness.app.core.StartMode
import org.mobileharness.app.measurement.MeasureStage
import org.mobileharness.app.measurement.PerformanceMarkers
import java.nio.ByteBuffer
import java.util.Base64
import java.util.IdentityHashMap

internal class ModelRequestAssembler(private val asset: (String) -> String) {
    private val gson = GsonBuilder().serializeNulls().create()
    private val profile = read("request-profiles.json").objectValue()
    val executionTools: JsonArray = read("gui/tools.execution.json").asJsonArray
    val observationTools: JsonArray = read("gui/tools.observation.json").asJsonArray
    private val placeholder = Regex("\\{\\{([A-Z_]+)\\}\\}")

    fun gui(context: GuiContext, control: PreparationControl? = null): ByteArray = preflight {
        control?.checkpoint(PreparationStage.CONTEXT)
        val images = pipelineImages(control)
        val options = context.options
        require(options.task.isNotBlank() && options.gui.model.isNotBlank())
        if (options.startMode == StartMode.HOME_AUTO) {
            require(options.homePackage.isNotBlank() && options.initialPackage == options.homePackage)
            require(options.authorizedPackages.isNotEmpty())
            require(options.authorizedAppLabels.keys.all { it in options.authorizedPackages })
        }
        val notice = context.returnNoticeIndex
        require(notice == null || notice in 0..context.history.size)
        require(context.phase == Phase.ORIGINAL || notice == null || notice == 0)
        val taskFile = when (context.phase) {
            Phase.ORIGINAL -> "gui/original.task.txt"
            Phase.RECOVERY -> "gui/recovery.task.txt"
            Phase.VERIFY -> "gui/verify.task.txt"
            Phase.CONFIRM -> "gui/confirm.task.txt"
        }
        if (context.phase != Phase.ORIGINAL) require(context.objective.isNotBlank())
        val conditions = context.conditions.joinToString("\n") {
            control?.checkpoint(PreparationStage.CONTEXT)
            "- $it"
        }
        val slots = mapOf(
            "ORIGINAL_TASK" to options.task,
            "INITIAL_APP_PACKAGE" to options.initialPackage,
            "AUTHORIZED_APP_PACKAGES_JSON" to checked(control) { gson.toJson(options.authorizedPackages.sorted()) },
            "START_MODE" to options.startMode.name,
            "HOME_APP_PACKAGE" to options.homePackage,
            "AUTHORIZED_APP_LABELS_JSON" to checked(control) { gson.toJson(options.authorizedAppLabels.toSortedMap()) },
            "REMAINING_OBJECTIVE" to context.objective,
            "OBSERVABLE_COMPLETION_CONDITIONS" to conditions,
            "CHECK_OBJECTIVE" to context.objective,
            "REQUIRED_VISIBLE_EVIDENCE" to conditions,
            "FINAL_CONFIRMATION_OBJECTIVE" to context.objective,
            "VISIBLE_FINAL_STATE" to conditions,
        )
        val messages = JsonArray()
        val guiSystem = text("gui/system.txt", control)
        val system = when (options.adapterVersion) {
            FlashToolProtocol.VERSION -> guiSystem + "\n\n" + text("gui/flash-namespaced.system.txt", control)
            "1.5.0", "1.6.0" -> guiSystem + "\n\n" + text("gui/flash-protocol.system.txt", control)
            else -> guiSystem
        }
        messages.add(message("system", system))
        messages.add(message("user", render(text(taskFile, control), slots, control)))
        context.history.forEachIndexed { index, turn ->
            control?.checkpoint(PreparationStage.CONTEXT, completed = index.toLong(), total = context.history.size.toLong())
            if (notice == index) messages.add(message("user", text("gui/control.returned.txt", control)))
            val arguments = StrictJson.parse(turn.reply.argumentsJson).objectValue()
            val wireName = if (options.adapterVersion == FlashToolProtocol.VERSION)
                FlashToolProtocol.wireName(turn.reply.action.name) else turn.reply.action.name
            val function = obj("name" to wireName, "arguments" to turn.reply.argumentsJson)
            val historyTools = if (context.phase == Phase.VERIFY || context.phase == Phase.CONFIRM) observationTools else executionTools
            val matching = historyTools.singleOrNull { it.objectValue().required("function").objectValue().required("name").stringValue() == turn.reply.action.name }
                ?: error("History tool")
            ToolSchema.validate(arguments, matching.objectValue().required("function").objectValue().required("parameters").objectValue())
            val calls = JsonArray().apply { add(obj("id" to turn.reply.callId, "type" to "function", "function" to function)) }
            messages.add(obj("role" to "assistant", "content" to JsonNull.INSTANCE, "tool_calls" to calls))
            messages.add(obj("role" to "tool", "tool_call_id" to turn.reply.callId,
                "content" to gson.toJson(obj("execution_status" to turn.result.status,
                    "message" to (turn.result.failureReason?.modelFeedback ?: turn.result.message)))))
        }
        if (notice == context.history.size) messages.add(message("user", text("gui/control.returned.txt", control)))
        val frame = context.frame
        val observation = render(text("gui-observation.template.txt", control), mapOf(
            "FRAME_ID" to frame.id, "IMAGE_WIDTH" to frame.width.toString(),
            "IMAGE_HEIGHT" to frame.height.toString(), "GUI_PHASE" to context.phase.name), control)
        val content = JsonArray().apply {
            add(obj("type" to "text", "text" to observation))
            if (context.protocolFailureReason != null) {
                require(options.adapterVersion in setOf("1.6.0", FlashToolProtocol.VERSION))
                GuiProtocolCorrection.reason(context.protocolFailureReason)?.let { reason ->
                    add(obj("type" to "text", "text" to render(text("gui/flash-protocol.correction.txt", control),
                        mapOf("VALIDATION_REASON" to reason.name), control)))
                }
            }
            add(image(frame, control, 0, images))
        }
        messages.add(obj("role" to "user", "content" to content))
        val body = common(options.gui.model, "gui_body_overrides")
        body.add("messages", messages)
        val tools = if (context.phase == Phase.VERIFY || context.phase == Phase.CONFIRM) observationTools else executionTools
        body.add("tools", if (options.adapterVersion == FlashToolProtocol.VERSION) FlashToolProtocol.tools(tools) else tools.deepCopy())
        encode(body, control, images)
    }

    fun planner(context: PlannerContext, control: PreparationControl? = null): ByteArray = preflight {
        control?.checkpoint(PreparationStage.CONTEXT)
        val images = pipelineImages(control)
        require(context.callIndex in 1..2)
        require(context.options.harness && context.options.task.isNotBlank() && context.options.planner.model.isNotBlank())
        require(context.frames.isNotEmpty() && context.frames.size <= 3)
        require(context.frames.map { it.id }.distinct().size == context.frames.size)
        require(context.frames.count { it.id == context.currentFrameId } == 1)
        require(context.preHandoffFrameId == null || context.frames.any { it.id == context.preHandoffFrameId })
        require(context.preHandoffFrameId != context.currentFrameId)
        require(context.callIndex != 1 || context.frames.size <= 2)
        val input = obj("planner_call_index" to context.callIndex,
            "original_task_verbatim" to context.options.task,
            "current_frame_id" to context.currentFrameId,
            "pre_handoff_frame_id" to context.preHandoffFrameId,
            "verification_failed" to context.verificationFailed)
        val actions = JsonArray()
        context.completedActions.filter {
            control?.checkpoint(PreparationStage.CONTEXT)
            it.result.status == "completed" && it.reply.action.name != "finish"
        }.forEach { turn ->
            control?.checkpoint(PreparationStage.CONTEXT)
            actions.add(obj("action" to turn.reply.action.name,
                "arguments" to StrictJson.parse(turn.reply.argumentsJson), "execution_status" to "completed"))
        }
        input.add("own_action_history", actions)
        val descriptions = JsonArray()
        context.frames.forEach { frame ->
            control?.checkpoint(PreparationStage.CONTEXT)
            descriptions.add(obj("evidence_id" to frame.id,
            "width" to frame.width, "height" to frame.height,
            "is_latest_observation" to (frame.id == context.currentFrameId),
            "is_pre_handoff" to (frame.id == context.preHandoffFrameId))) }
        input.add("images", descriptions)
        input.add("verification_capabilities", obj("mode" to "current_frame_only",
            "allowed_operations" to JsonArray().apply { add("observe_current_frame"); add("wait_for_refresh") },
            "navigation_allowed" to false))
        input.add("verification_update", if (context.callIndex == 1) JsonNull.INSTANCE else obj(
            "requested_objective" to context.checkObjective,
            "required_evidence" to gson.toJsonTree(context.checkConditions),
            "executor_report_unverified" to context.checkReport))
        val content = JsonArray().apply {
            add(obj("type" to "text", "text" to checked(control) { gson.toJson(input) }))
            context.frames.forEachIndexed { ordinal, frame ->
                control?.checkpoint(PreparationStage.CONTEXT)
                add(obj("type" to "text", "text" to "Public image evidence: ${frame.id}"))
                add(image(frame, control, ordinal, images))
            }
        }
        val messages = JsonArray().apply {
            add(message("system", text("planner/${if (context.callIndex == 1) "first" else "second"}.system.txt", control)))
            add(obj("role" to "user", "content" to content))
        }
        val body = common(context.options.planner.model, "planner_body_overrides")
        body.add("messages", messages)
        encode(body, control, images)
    }

    private fun common(model: String, overrides: String): JsonObject = profile.required("common_request_body").objectValue().deepCopy().apply {
        addProperty("model", model)
        profile.required(overrides).objectValue().entrySet().forEach { (key, value) -> add(key, value.deepCopy()) }
    }

    private fun pipelineImages(control: PreparationControl?): IdentityHashMap<JsonElement, PipelineImage>? =
        if (control?.mode == PreparationMode.PIPELINED) IdentityHashMap() else null

    private fun image(frame: ScreenFrame, control: PreparationControl?, ordinal: Int,
        images: IdentityHashMap<JsonElement, PipelineImage>?): JsonObject {
        control?.checkpoint(PreparationStage.CONTEXT, ordinal)
        if (frame.id.isBlank() || frame.width <= 0 || frame.height <= 0 || frame.png.size < 33 || frame.png.size >= 20_000_000) observationFailure()
        val signature = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        if (!frame.png.copyOfRange(0, 8).contentEquals(signature)) observationFailure()
        val header = ByteBuffer.wrap(frame.png)
        if (header.getInt(8) != 13 || header.getInt(12) != 0x49484452 || header.getInt(16) != frame.width || header.getInt(20) != frame.height) observationFailure()
        val prefix = "data:image/png;base64,"
        if (prefix.length + 4L * ((frame.png.size + 2L) / 3L) >= 20_000_000L) observationFailure()
        if (images != null) {
            // An identity-bound field descriptor, never a text marker matched against user content.
            val field = JsonPrimitive("")
            images[field] = PipelineImage(frame.png, ordinal)
            return obj("type" to "image_url", "image_url" to obj("url" to field), "max_pixels" to 2_621_440)
        }
        val work = {
            PerformanceMarkers.measure(MeasureStage.BASE64_ENCODE) {
                if (control == null) Base64.getEncoder().encodeToString(frame.png)
                else if (control.mode == PreparationMode.REFERENCE)
                    control.cost(PreparationCostStage.BASE64_BUILD, ordinal) { Base64.getEncoder().encodeToString(frame.png) }
                else ChunkedBase64Encoder.encode(frame.png, control, ordinal)
            }
        }
        val encoded = if (control == null) work() else control.cost(PreparationCostStage.BASE64_TOTAL, ordinal) {
            control.stage(PreparationStage.BASE64, ordinal, work)
        }
        control?.checkpoint(PreparationStage.CONTEXT, ordinal)
        return obj("type" to "image_url", "image_url" to obj("url" to prefix + encoded),
            "max_pixels" to 2_621_440)
    }

    private fun encode(body: JsonObject, control: PreparationControl?, images: IdentityHashMap<JsonElement, PipelineImage>?): ByteArray {
        if (images != null) {
            val owner = checkNotNull(control)
            return encodePipelineBody(owner) { PipelinedRequestEncoder.encode(gson, body, images, owner) }
        }
        val work = { PerformanceMarkers.measure(MeasureStage.JSON_ENCODE) { BoundedUtf8JsonEncoder.encode(gson, body, control) } }
        return if (control == null) work() else control.stage(PreparationStage.JSON, block = work)
    }

    private fun render(template: String, values: Map<String, String>, control: PreparationControl? = null): String = checked(control) {
        placeholder.replace(template) { match ->
            control?.checkpoint(PreparationStage.CONTEXT)
            values[match.groupValues[1]] ?: error("Missing template value")
        }
    }
    private fun message(role: String, content: String): JsonObject = obj("role" to role, "content" to content)
    private fun obj(vararg fields: Pair<String, Any?>): JsonObject = JsonObject().apply {
        fields.forEach { (key, value) -> add(key, if (value is JsonElement) value else gson.toJsonTree(value)) }
    }
    private inline fun <T> checked(control: PreparationControl?, block: () -> T): T {
        control?.checkpoint(PreparationStage.CONTEXT)
        val result = block()
        control?.checkpoint(PreparationStage.CONTEXT)
        return result
    }
    private fun text(name: String, control: PreparationControl? = null): String = checked(control) { asset(name) }
    private fun read(name: String): JsonElement = try { StrictJson.parse(text(name)) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { throw RunFailure("COORDINATOR", "INVALID_STATE") }
    private fun observationFailure(): Nothing = throw RunFailure("COORDINATOR", "OBSERVATION_UNAVAILABLE")
    private inline fun <T> preflight(block: () -> T): T = try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: RunFailure) { throw failure }
        catch (_: Exception) { throw RunFailure("COORDINATOR", "INVALID_STATE") }
}

/** Retain a complete candidate body through all enclosing stage/marker exit callbacks. */
internal fun encodePipelineBody(control: PreparationControl, build: () -> ByteArray): ByteArray {
    var owned: ByteArray? = null
    try {
        control.stage(PreparationStage.JSON) {
            PerformanceMarkers.measure(MeasureStage.JSON_ENCODE) { owned = build() }
        }
        return checkNotNull(owned)
    } catch (failure: Throwable) {
        owned?.fill(0)
        throw failure
    }
}
