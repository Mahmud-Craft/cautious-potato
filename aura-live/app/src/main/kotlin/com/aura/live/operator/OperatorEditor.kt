package com.aura.live.operator

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo

/**
 * Guarded editor and key handling.
 *
 * MAX prefers the accessibility InputMethod connection (bound to the focused
 * editor) over blind node mutation. Password and sensitive input types are
 * refused on both the node and the active EditorInfo, even when the app does
 * not set isPassword.
 *
 * Reliability rules learned from focused-window editor design:
 *  - a focused editor receives commitText directly; replacement selects all
 *    through the connection instead of trusting a node text snapshot;
 *  - ACTION_SET_TEXT is a first-class fallback and does not require knowing the
 *    previous content to replace a field;
 *  - unsupported editing keys on Android 8-12 fall back to verified node
 *    selection/text edits instead of always failing.
 */
object OperatorEditor {

    sealed class Outcome {
        data class Done(val viaIme: Boolean) : Outcome()
        data class Refused(val reason: String) : Outcome()
    }

    /** Cancels an in-flight keyboard-style typing session. */
    interface KeyboardWrite {
        fun cancel()
    }

    sealed class KeyboardStart {
        data class Started(val write: KeyboardWrite) : KeyboardStart()
        data class Refused(val reason: String) : KeyboardStart()
        data class Unavailable(val reason: String) : KeyboardStart()
    }

    private const val MAX_TEXT_LENGTH = 8192

    private val repeatableKeys = setOf(
        "backspace", "delete", "left", "right", "up", "down"
    )

    fun sensitiveInputType(inputType: Int): Boolean {
        val masked = inputType and
            (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)
        return masked == 0x81 || // text password
            masked == 0x91 || // text visible password
            masked == 0xe1 || // web password
            masked == 0x12 // number password
    }

    fun isEditable(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString().orEmpty()
        if (className.contains("EditText", ignoreCase = true)) return true
        if (runCatching { node.isEditable }.getOrDefault(false)) return true
        return runCatching {
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        }.getOrDefault(false)
    }

    fun isSensitive(node: AccessibilityNodeInfo): Boolean {
        val password = runCatching { node.isPassword }.getOrDefault(false)
        val type = runCatching { node.inputType }.getOrDefault(0)
        return password || sensitiveInputType(type)
    }

    /**
     * Type [text] into [node]. When [replace] is true the field content is
     * replaced; otherwise the text is inserted at the current cursor/selection.
     * Password and sensitive fields are refused before any edit.
     */
    fun typeInto(
        service: AccessibilityService,
        windowId: Int,
        targetPackage: String,
        node: AccessibilityNodeInfo,
        text: String,
        replace: Boolean
    ): Outcome {
        if (text.isEmpty() || text.length > MAX_TEXT_LENGTH) {
            return Outcome.Refused("Text must be 1 to $MAX_TEXT_LENGTH characters.")
        }
        validateTarget(windowId, targetPackage, node)?.let { return it }
        val nodePackage = node.packageName?.toString().orEmpty()

        val hintShown = runCatching { node.isShowingHintText }.getOrDefault(false)
        val existingRaw = runCatching { node.text?.toString() }.getOrNull()
        val existing = if (hintShown) "" else existingRaw
        val selStart = runCatching { node.textSelectionStart }.getOrDefault(-1)
        val selEnd = runCatching { node.textSelectionEnd }.getOrDefault(-1)
        val hasSelection = existing != null && selStart >= 0 && selEnd >= 0 &&
            selStart <= existing.length && selEnd <= existing.length
        val focused = runCatching { node.isFocused }.getOrDefault(false)

        // Preferred path: the accessibility InputMethod connection (API 33+),
        // only when that connection is bound to this focused editor's package.
        if (Build.VERSION.SDK_INT >= 33 && focused) {
            val api33 = Api33.typeInto(
                service = service,
                targetPackage = targetPackage,
                nodePackage = nodePackage,
                text = text,
                replace = replace,
                existing = existing
            )
            if (api33 != null) return api33
        }

        // Fallback: ACTION_SET_TEXT. Replacing a whole field does not need the
        // old value. Inserting still requires a verified cursor and content.
        val result = if (replace) {
            text
        } else {
            if (existing == null || !hasSelection) {
                return Outcome.Refused(
                    "MAX could not verify the field content or cursor. Tap the field or use replace=true."
                )
            }
            val start = minOf(selStart, selEnd)
            val end = maxOf(selStart, selEnd)
            existing.replaceRange(start, end, text)
        }
        val cursor = if (replace) {
            text.length
        } else {
            minOf(selStart, selEnd) + text.length
        }
        if (!applyNodeText(node, result, cursor)) {
            return Outcome.Refused(
                "Could not type into this field. The app may block text injection."
            )
        }
        return Outcome.Done(viaIme = false)
    }

    /**
     * Type like a keyboard: one code point at a time through the focused
     * editor's Android 13+ accessibility InputMethod connection, with a short
     * pause between keys so suggestions, autocomplete and counters update as
     * if a person typed. Every character re-validates the active app window,
     * the same focused field and the editor's non-sensitive input type.
     *
     * Returns [KeyboardStart.Unavailable] when the per-character connection is
     * not usable so the caller can fall back honestly to [typeInto].
     */
    fun writeKeyboard(
        service: AccessibilityService,
        windowId: Int,
        targetPackage: String,
        node: AccessibilityNodeInfo,
        text: String,
        replace: Boolean,
        keyDelayMs: Long,
        shouldContinue: () -> Boolean,
        onFinished: (Outcome) -> Unit
    ): KeyboardStart {
        if (text.isEmpty() || text.length > MAX_TEXT_LENGTH) {
            return KeyboardStart.Refused("Text must be 1 to $MAX_TEXT_LENGTH characters.")
        }
        validateTarget(windowId, targetPackage, node)?.let {
            return KeyboardStart.Refused(it.reason)
        }
        val nodePackage = node.packageName?.toString().orEmpty()
        val hintShown = runCatching { node.isShowingHintText }.getOrDefault(false)
        val existingRaw = runCatching { node.text?.toString() }.getOrNull()
        val existing = if (hintShown) "" else existingRaw
        val focused = runCatching { node.isFocused }.getOrDefault(false)
        if (Build.VERSION.SDK_INT >= 33 && focused) {
            return Api33.startKeyboardWrite(
                service = service,
                targetPackage = targetPackage,
                windowId = windowId,
                node = node,
                nodePackage = nodePackage,
                text = text,
                replace = replace,
                existing = existing,
                keyDelayMs = keyDelayMs.coerceIn(5L, 60L),
                shouldContinue = shouldContinue,
                onFinished = onFinished
            )
        }
        return KeyboardStart.Unavailable(
            if (Build.VERSION.SDK_INT < 33) {
                "requires Android 13 or newer"
            } else {
                "text field is not focused"
            }
        )
    }

    /**
     * True when the Android 13+ accessibility InputMethod connection is bound
     * to the active package and can receive keys right now. Used to wait
     * briefly after a focus tap instead of falling back immediately.
     */
    fun keyboardConnectionReady(
        service: AccessibilityService,
        targetPackage: String
    ): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        return Api33.isReady(service, targetPackage)
    }

    private fun validateTarget(
        windowId: Int,
        targetPackage: String,
        node: AccessibilityNodeInfo
    ): Outcome.Refused? {
        if (!runCatching { node.refresh() }.getOrDefault(false)) {
            return Outcome.Refused("The text field changed. Run screen_look again.")
        }
        val nodePackage = node.packageName?.toString().orEmpty()
        if (node.windowId != windowId ||
            (nodePackage.isNotEmpty() && nodePackage != targetPackage)
        ) {
            return Outcome.Refused(
                "The text field is no longer in the active window. Run screen_look again."
            )
        }
        if (!node.isVisibleToUser || !node.isEnabled || !isEditable(node)) {
            return Outcome.Refused("That element is not an editable text field.")
        }
        if (isSensitive(node)) {
            return Outcome.Refused(
                "That is a password or sensitive field. MAX never types passwords or PINs."
            )
        }
        return null
    }

    /**
     * Send an explicit editing key to the focused, non-sensitive editor.
     * Prefers the accessibility InputMethod connection (API 33+); on older
     * releases supported keys fall back to verified node selection/text edits.
     */
    fun sendKey(
        service: AccessibilityService,
        root: AccessibilityNodeInfo,
        windowId: Int,
        targetPackage: String,
        key: String,
        count: Int
    ): Outcome {
        val focused = runCatching {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
            ?: return Outcome.Refused("No text field has focus. Tap a field and run screen_look first.")
        if (!runCatching { focused.refresh() }.getOrDefault(false)) {
            return Outcome.Refused("The focused field changed. Run screen_look again.")
        }
        val nodePackage = focused.packageName?.toString().orEmpty()
        if (focused.windowId != windowId ||
            (nodePackage.isNotEmpty() && nodePackage != targetPackage) ||
            !focused.isVisibleToUser || !focused.isEnabled ||
            !isEditable(focused)
        ) {
            return Outcome.Refused("The focused field is not editable in the active window.")
        }
        if (isSensitive(focused)) {
            return Outcome.Refused(
                "That is a password or sensitive field. MAX never sends keys to it."
            )
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val viaIme = Api33.sendKey(
                service = service,
                targetPackage = targetPackage,
                nodePackage = nodePackage,
                key = key,
                count = count
            )
            if (viaIme != null) return viaIme
        }
        return nodeSendKey(service, root, windowId, targetPackage, focused, key, count)
    }

    /**
     * Submit the focused field: prefer its IME action through the editor
     * connection (API 33+), then ACTION_IME_ENTER (API 30+), then a visible
     * interactive control (never another editable field).
     */
    fun submitFocused(
        service: AccessibilityService,
        root: AccessibilityNodeInfo,
        windowId: Int,
        targetPackage: String
    ): Boolean {
        val focused = runCatching {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        if (focused != null && focused.windowId == windowId && isEditable(focused) &&
            !isSensitive(focused)
        ) {
            val nodePackage = focused.packageName?.toString().orEmpty()
            if (Build.VERSION.SDK_INT >= 33) {
                val performed = Api33.submitViaIme(
                    service = service,
                    targetPackage = targetPackage,
                    nodePackage = nodePackage
                )
                if (performed != null) return performed
            }
            if (Build.VERSION.SDK_INT >= 30) {
                val imeEnter = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                if (runCatching { focused.performAction(imeEnter) }.getOrDefault(false)) {
                    return true
                }
            }
        }

        val labels = setOf("search", "go", "send", "submit", "done", "ok", "enter")
        var target: AccessibilityNodeInfo? = null
        walk(root) { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@walk false
            if (isEditable(node) || isSensitive(node)) return@walk false
            val label = visibleLabel(node)
            if (label in labels || label.startsWith("search ")) {
                target = clickableSelfOrAncestor(node) ?: node
                true
            } else {
                false
            }
        }
        val button = target ?: return false
        return runCatching {
            button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
    }

    /** Applies text and cursor to a verified node through ACTION_SET_TEXT. */
    private fun applyNodeText(
        node: AccessibilityNodeInfo,
        content: String,
        cursor: Int
    ): Boolean {
        val arguments = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                content
            )
        }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val changed = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        }.getOrDefault(false)
        if (!changed) return false
        runCatching {
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    val safe = cursor.coerceIn(0, content.length)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, safe)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, safe)
                }
            )
        }
        return true
    }

    /** Editing keys without an InputMethod connection (Android 8-12). */
    private fun nodeSendKey(
        service: AccessibilityService,
        root: AccessibilityNodeInfo,
        windowId: Int,
        targetPackage: String,
        node: AccessibilityNodeInfo,
        key: String,
        count: Int
    ): Outcome {
        if (isLiteralKey(key)) {
            val times = count.coerceIn(1, 20)
            val content = nodeText(node)
                ?: return Outcome.Refused("MAX could not verify the field content for editing.")
            val start = runCatching { node.textSelectionStart }.getOrDefault(-1)
            val end = runCatching { node.textSelectionEnd }.getOrDefault(-1)
            val validSelection = start >= 0 && end >= 0 &&
                start <= content.length && end <= content.length
            val lo = if (validSelection) minOf(start, end) else content.length
            val hi = if (validSelection) maxOf(start, end) else content.length
            val added = key.repeat(times)
            val updated = content.replaceRange(lo, hi, added)
            val cursor = (lo + added.length).coerceIn(0, updated.length)
            return if (applyNodeText(node, updated, cursor)) {
                Outcome.Done(viaIme = false)
            } else {
                Outcome.Refused("The app did not accept the text edit. Nothing else was tried.")
            }
        }
        val times = if (key in repeatableKeys) count.coerceIn(1, 20) else 1
        return when (key) {
            "enter" -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    val imeEnter = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                    if (runCatching { node.performAction(imeEnter) }.getOrDefault(false)) {
                        return Outcome.Done(viaIme = false)
                    }
                }
                if (submitFocused(service, root, windowId, targetPackage)) {
                    Outcome.Done(viaIme = false)
                } else {
                    Outcome.Refused("Could not submit this field.")
                }
            }
            "tab" -> Outcome.Refused(
                "Tab navigation requires Android 13 or newer in this field."
            )
            "up", "down" -> Outcome.Refused(
                "Up and down cursor movement requires Android 13 or newer; tap the position instead."
            )
            "select_all" -> {
                val existing = nodeText(node)
                    ?: return Outcome.Refused("MAX could not verify the field content.")
                if (existing.isEmpty()) {
                    return Outcome.Refused("The field is empty, so there is nothing to select.")
                }
                val selected = runCatching {
                    node.performAction(
                        AccessibilityNodeInfo.ACTION_SET_SELECTION,
                        Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(
                                AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                                existing.length
                            )
                        }
                    )
                }.getOrDefault(false)
                if (selected) Outcome.Done(viaIme = false)
                else Outcome.Refused("The app did not accept the selection action.")
            }
            "left", "right", "home", "end" -> {
                val existing = nodeText(node)
                    ?: return Outcome.Refused("MAX could not verify the field content.")
                val start = runCatching { node.textSelectionStart }.getOrDefault(-1)
                val end = runCatching { node.textSelectionEnd }.getOrDefault(-1)
                val validSelection = start >= 0 && end >= 0 &&
                    start <= existing.length && end <= existing.length
                val lo = if (validSelection) minOf(start, end) else existing.length
                val hi = if (validSelection) maxOf(start, end) else existing.length
                var cursor = when (key) {
                    "home" -> 0
                    "end" -> existing.length
                    "left" -> if (lo != hi) lo else (lo - times).coerceAtLeast(0)
                    else -> if (lo != hi) hi else (hi + times).coerceAtMost(existing.length)
                }
                cursor = cursor.coerceIn(0, existing.length)
                val moved = runCatching {
                    node.performAction(
                        AccessibilityNodeInfo.ACTION_SET_SELECTION,
                        Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
                        }
                    )
                }.getOrDefault(false)
                if (moved) Outcome.Done(viaIme = false)
                else Outcome.Refused("The app did not accept the cursor movement.")
            }
            "backspace", "delete" -> {
                var content = nodeText(node)
                    ?: return Outcome.Refused("MAX could not verify the field content for editing.")
                val start = runCatching { node.textSelectionStart }.getOrDefault(-1)
                val end = runCatching { node.textSelectionEnd }.getOrDefault(-1)
                val validSelection = start >= 0 && end >= 0 &&
                    start <= content.length && end <= content.length
                var from = if (validSelection) minOf(start, end) else content.length
                var to = if (validSelection) maxOf(start, end) else content.length
                var changed = false
                repeat(times) {
                    if (from != to) {
                        content = content.removeRange(from, to)
                        to = from
                        changed = true
                    } else if (key == "backspace") {
                        if (from > 0) {
                            content = content.removeRange(from - 1, from)
                            from -= 1
                            to = from
                            changed = true
                        }
                    } else if (from < content.length) {
                        content = content.removeRange(from, from + 1)
                        changed = true
                    }
                }
                if (!changed) {
                    return Outcome.Refused(
                        if (key == "backspace") {
                            "There is nothing to delete before the cursor."
                        } else {
                            "There is nothing to delete after the cursor."
                        }
                    )
                }
                if (applyNodeText(node, content, from)) {
                    Outcome.Done(viaIme = false)
                } else {
                    Outcome.Refused("The app did not accept the text edit. Nothing else was tried.")
                }
            }
            else -> Outcome.Refused("Unsupported editor key.")
        }
    }

    private fun splitCodePoints(text: String): List<String> {
        val units = ArrayList<String>(text.length)
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val length = Character.charCount(codePoint)
            units.add(text.substring(index, index + length))
            index += length
        }
        return units
    }

    private fun nodeText(node: AccessibilityNodeInfo): String? {
        val hint = runCatching { node.isShowingHintText }.getOrDefault(false)
        if (hint) return ""
        return runCatching { node.text?.toString() }.getOrNull()
    }

    private fun isLiteralKey(key: String): Boolean {
        if (key.isEmpty() || key.codePointCount(0, key.length) != 1) return false
        val codePoint = key.codePointAt(0)
        if (Character.isISOControl(codePoint) || !Character.isDefined(codePoint)) return false
        return !Character.isWhitespace(codePoint) || codePoint == ' '.code
    }

    /**
     * Isolated API 33+ accessibility InputMethod code. Keeping every reference
     * to InputMethod and its connection in this nested object means older
     * Android releases never verify or load these types; callers check
     * Build.VERSION.SDK_INT before entering.
     */
    private object Api33 {

        private sealed class ImeState {
            data class Ready(
                val connection:
                    android.accessibilityservice.InputMethod.AccessibilityInputConnection,
                val info: EditorInfo
            ) : ImeState()

            data class NotReady(val reason: String) : ImeState()
            object Sensitive : ImeState()
        }

        private fun imeState(
            service: AccessibilityService,
            targetPackage: String,
            nodePackage: String
        ): ImeState {
            val ime = runCatching { service.inputMethod }.getOrNull()
                ?: return ImeState.NotReady("input method unavailable")
            val started = runCatching { ime.currentInputStarted }.getOrDefault(false)
            if (!started) return ImeState.NotReady("input method not started")
            val info = runCatching { ime.currentInputEditorInfo }.getOrNull()
                ?: return ImeState.NotReady("no editor info")
            val infoPackage = info.packageName?.toString().orEmpty()
            if (infoPackage.isEmpty()) {
                return ImeState.NotReady("editor package missing")
            }
            if (infoPackage != nodePackage || nodePackage != targetPackage) {
                return ImeState.NotReady("editor package mismatch")
            }
            if (sensitiveInputType(info.inputType)) return ImeState.Sensitive
            val connection = runCatching { ime.currentInputConnection }.getOrNull()
                ?: return ImeState.NotReady("no input connection")
            return ImeState.Ready(connection, info)
        }

        fun isReady(service: AccessibilityService, targetPackage: String): Boolean =
            imeState(service, targetPackage, targetPackage) is ImeState.Ready

        fun typeInto(
            service: AccessibilityService,
            targetPackage: String,
            nodePackage: String,
            text: String,
            replace: Boolean,
            existing: String?
        ): Outcome? {
            val state = when (val resolved =
                imeState(service, targetPackage, nodePackage)
            ) {
                is ImeState.NotReady -> return null
                is ImeState.Sensitive -> return Outcome.Refused(
                    "That is a password or sensitive field. MAX never types passwords or PINs."
                )
                is ImeState.Ready -> resolved
            }
            return try {
                if (replace) {
                    if (existing != null) {
                        state.connection.setSelection(0, existing.length)
                    } else {
                        // The node did not expose its text. Select all through
                        // the editor itself rather than guessing a length.
                        state.connection.performContextMenuAction(android.R.id.selectAll)
                    }
                }
                state.connection.commitText(text, 1, null)
                Outcome.Done(viaIme = true)
            } catch (_: Exception) {
                Outcome.Refused("The editor rejected the text. Nothing else was tried.")
            }
        }

        fun sendKey(
            service: AccessibilityService,
            targetPackage: String,
            nodePackage: String,
            key: String,
            count: Int
        ): Outcome? {
            val state = when (val resolved =
                imeState(service, targetPackage, nodePackage)
            ) {
                is ImeState.NotReady -> return null
                is ImeState.Sensitive -> return Outcome.Refused(
                    "That is a password or sensitive field. MAX never sends keys to it."
                )
                is ImeState.Ready -> resolved
            }
            val info = state.info
            val connection = state.connection
            val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
            return try {
                if (isLiteralKey(key)) {
                    repeat(count.coerceIn(1, 20)) {
                        connection.commitText(key, 1, null)
                    }
                    Outcome.Done(viaIme = true)
                } else when (key) {
                    "select_all" -> {
                        connection.performContextMenuAction(android.R.id.selectAll)
                        Outcome.Done(viaIme = true)
                    }
                    "tab" -> {
                        val canNavigate = action == EditorInfo.IME_ACTION_NEXT ||
                            info.imeOptions and EditorInfo.IME_FLAG_NAVIGATE_NEXT != 0
                        if (!canNavigate) {
                            Outcome.Refused(
                                "Tab navigation is not supported by this field."
                            )
                        } else {
                            connection.performEditorAction(EditorInfo.IME_ACTION_NEXT)
                            Outcome.Done(viaIme = true)
                        }
                    }
                    "enter" -> {
                        if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
                            connection.performEditorAction(action)
                        } else {
                            sendKeyEvents(connection, KeyEvent.KEYCODE_ENTER, 1, 0)
                        }
                        Outcome.Done(viaIme = true)
                    }
                    else -> {
                        val code = when (key) {
                            "backspace" -> KeyEvent.KEYCODE_DEL
                            "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
                            "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                            "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                            "up" -> KeyEvent.KEYCODE_DPAD_UP
                            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                            "home" -> KeyEvent.KEYCODE_MOVE_HOME
                            "end" -> KeyEvent.KEYCODE_MOVE_END
                            else -> return Outcome.Refused("Unsupported editor key.")
                        }
                        val times = if (key in repeatableKeys) count.coerceIn(1, 20) else 1
                        sendKeyEvents(connection, code, times, 0)
                        Outcome.Done(viaIme = true)
                    }
                }
            } catch (_: Exception) {
                Outcome.Refused("The editor rejected the key. Nothing else was tried.")
            }
        }

        /**
         * Commit one code point per main-loop turn through the bound editor
         * connection. Returning Unavailable means the connection is not ready
         * yet and the caller may retry briefly before using the verified
         * whole-text fallback.
         */
        fun startKeyboardWrite(
            service: AccessibilityService,
            targetPackage: String,
            windowId: Int,
            node: AccessibilityNodeInfo,
            nodePackage: String,
            text: String,
            replace: Boolean,
            existing: String?,
            keyDelayMs: Long,
            shouldContinue: () -> Boolean,
            onFinished: (Outcome) -> Unit
        ): KeyboardStart {
            val first = when (val state =
                imeState(service, targetPackage, nodePackage)
            ) {
                is ImeState.NotReady -> return KeyboardStart.Unavailable(state.reason)
                is ImeState.Sensitive -> return KeyboardStart.Refused(
                    "That is a password or sensitive field. MAX never types passwords or PINs."
                )
                is ImeState.Ready -> state
            }
            val units = splitCodePoints(text)
            if (units.isEmpty()) {
                return KeyboardStart.Refused("No text was provided to type.")
            }
            return try {
                if (replace) {
                    if (existing != null) {
                        first.connection.setSelection(0, existing.length)
                    } else {
                        first.connection.performContextMenuAction(android.R.id.selectAll)
                    }
                }
                val handler = Handler(Looper.getMainLooper())
                var cancelled = false
                var index = 0
                val step = object : Runnable {
                    override fun run() {
                        if (cancelled) return
                        if (!shouldContinue()) {
                            cancelled = true
                            return
                        }
                        if (index >= units.size) {
                            onFinished(Outcome.Done(viaIme = true))
                            return
                        }
                        val target = when (val resolved =
                            OperatorGuard.resolve(service, allowOwn = false)
                        ) {
                            is OperatorGuard.Target.Ok -> resolved
                            is OperatorGuard.Target.Blocked -> {
                                onFinished(Outcome.Refused(resolved.message))
                                return
                            }
                        }
                        if (target.windowId != windowId ||
                            target.packageName != targetPackage
                        ) {
                            onFinished(
                                Outcome.Refused(
                                    "Typing stopped because the active app window changed."
                                )
                            )
                            return
                        }

                        // Resolve the focused field fresh on every character
                        // instead of trusting a node captured before the first
                        // commit: Compose and WebView editors often replace
                        // their accessibility node after the first edit.
                        val focused = runCatching {
                            target.root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        }.getOrNull()
                        val stillFocused = focused != null &&
                            runCatching { focused.windowId == windowId }.getOrDefault(false) &&
                            runCatching {
                                focused.packageName?.toString() == targetPackage
                            }.getOrDefault(false) &&
                            runCatching { focused.isVisibleToUser }.getOrDefault(false) &&
                            runCatching { focused.isEnabled }.getOrDefault(false) &&
                            runCatching { focused.isFocused }.getOrDefault(false) &&
                            runCatching { isEditable(focused) }.getOrDefault(false) &&
                            runCatching { !isSensitive(focused) }.getOrDefault(false)
                        if (!stillFocused) {
                            onFinished(
                                Outcome.Refused(
                                    "Typing stopped because the text field changed or lost focus."
                                )
                            )
                            return
                        }
                        val current = when (val state =
                            imeState(service, targetPackage, targetPackage)
                        ) {
                            is ImeState.NotReady -> {
                                onFinished(
                                    Outcome.Refused(
                                        "Typing stopped because the keyboard connection or text field changed."
                                    )
                                )
                                return
                            }
                            is ImeState.Sensitive -> {
                                onFinished(
                                    Outcome.Refused(
                                        "That is a password or sensitive field. MAX never types passwords or PINs."
                                    )
                                )
                                return
                            }
                            is ImeState.Ready -> state
                        }
                        try {
                            current.connection.commitText(units[index], 1, null)
                        } catch (_: Exception) {
                            onFinished(
                                Outcome.Refused(
                                    "The editor rejected the text. Nothing else was tried."
                                )
                            )
                            return
                        }
                        index++
                        if (index >= units.size) {
                            onFinished(Outcome.Done(viaIme = true))
                        } else {
                            handler.postDelayed(this, keyDelayMs.coerceIn(1L, 60L))
                        }
                    }
                }
                val handle = object : KeyboardWrite {
                    override fun cancel() {
                        cancelled = true
                        handler.removeCallbacks(step)
                    }
                }
                handler.post(step)
                KeyboardStart.Started(handle)
            } catch (_: Exception) {
                KeyboardStart.Refused(
                    "The editor rejected the text. Nothing else was tried."
                )
            }
        }

        fun submitViaIme(
            service: AccessibilityService,
            targetPackage: String,
            nodePackage: String
        ): Boolean? {
            val state = when (val resolved =
                imeState(service, targetPackage, nodePackage)
            ) {
                is ImeState.NotReady -> return null
                is ImeState.Sensitive -> return false
                is ImeState.Ready -> resolved
            }
            val action = state.info.imeOptions and EditorInfo.IME_MASK_ACTION
            if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
                return runCatching {
                    state.connection.performEditorAction(action)
                    true
                }.getOrDefault(false)
            }
            return null
        }

        private fun sendKeyEvents(
            connection: android.accessibilityservice.InputMethod.AccessibilityInputConnection,
            keyCode: Int,
            times: Int,
            metaState: Int
        ) {
            repeat(times.coerceIn(1, 20)) {
                val now = SystemClock.uptimeMillis()
                connection.sendKeyEvent(
                    KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState)
                )
                connection.sendKeyEvent(
                    KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState)
                )
            }
        }
    }

    private fun visibleLabel(node: AccessibilityNodeInfo): String {
        val raw = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString(),
            node.hintText?.toString()
        ).joinToString(" ")
        return raw.lowercase().replace(Regex("\\s+"), " ").trim()
    }

    private fun clickableSelfOrAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 8) {
            if (current.isClickable && current.isEnabled) return current
            current = current.parent
            depth++
        }
        return null
    }

    private fun walk(node: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Boolean): Boolean {
        if (visit(node)) return true
        for (index in 0 until node.childCount) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            if (walk(child, visit)) return true
        }
        return false
    }
}
