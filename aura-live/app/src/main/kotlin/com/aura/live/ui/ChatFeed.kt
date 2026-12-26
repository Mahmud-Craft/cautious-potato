package com.aura.live.ui

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.aura.live.data.ChatMessage
import com.aura.live.data.ChatRepository
import com.aura.live.data.ChatRole

/**
 * The inline conversation under the orb. Saved turns, live drafts, and tool
 * chips all share the same clay language and auto-scroll together.
 */
class ChatFeed(
    private val activity: Activity,
    private val scroll: ScrollView,
    private val container: LinearLayout,
    private val empty: View,
    private val repository: ChatRepository,
    private val assistantName: () -> String
) {

    private class Chip(val row: View, val surface: View, val text: TextView, val name: String)

    private val chips = HashMap<String, Chip>()
    private var draftUserRow: LinearLayout? = null
    private var draftUserText: TextView? = null
    private var draftModelRow: LinearLayout? = null
    private var draftModelText: TextView? = null

    private val userColor = Color.parseColor("#BFE3FF")
    private val modelColor = Color.parseColor("#F8FAFF")
    private val slate = Color.parseColor("#2B3350")
    private val muted = Color.parseColor("#6F7894")
    private val chipRunning = Color.parseColor("#FFE7A8")
    private val chipOk = Color.parseColor("#C8F3D4")
    private val chipFail = Color.parseColor("#FFC9D4")
    private var textScale = 1f

    /** Chat text size preference, expressed as a 0.85–1.30 multiplier. */
    fun setTextScale(percent: Int) {
        textScale = percent.coerceIn(85, 130) / 100f
    }

    fun preload() {
        repository.loadRecent(64) { messages ->
            container.removeAllViews()
            chips.clear()
            draftUserRow = null
            draftUserText = null
            draftModelRow = null
            draftModelText = null
            for (message in messages) addMessage(message, animate = false)
            refreshEmpty()
            scrollToBottom()
        }
    }

    fun appendSaved(message: ChatMessage) {
        discardDraft(draftUserRow)
        discardDraft(draftModelRow)
        draftUserRow = null
        draftUserText = null
        draftModelRow = null
        draftModelText = null
        addMessage(message, animate = true)
        refreshEmpty()
        scrollToBottom()
    }

    private fun discardDraft(row: LinearLayout?) {
        row?.let { container.removeView(it) }
    }

    fun setDrafts(userText: String, modelText: String) {
        if (userText.isNotBlank()) {
            if (draftUserRow == null) {
                val pair = createBubble(
                    text = userText,
                    role = ChatRole.USER,
                    label = activity.getString(com.aura.live.R.string.you),
                    animate = false
                )
                draftUserRow = pair.first
                draftUserText = pair.second
                container.addView(pair.first)
            } else {
                draftUserText?.text = userText
                draftUserRow?.visibility = View.VISIBLE
            }
        } else {
            hideDraft(draftUserRow, draftUserText)
        }

        if (modelText.isNotBlank()) {
            if (draftModelRow == null) {
                val pair = createBubble(
                    text = modelText,
                    role = ChatRole.MODEL,
                    label = assistantName().uppercase(),
                    animate = false
                )
                draftModelRow = pair.first
                draftModelText = pair.second
                container.addView(pair.first)
            } else {
                draftModelText?.text = modelText
                draftModelRow?.visibility = View.VISIBLE
            }
        } else {
            hideDraft(draftModelRow, draftModelText)
        }
        refreshEmpty()
        scrollToBottom()
    }

    fun startTool(callId: String, name: String) {
        val chip = buildChip(name, "$name is working…", chipRunning)
        chips[callId] = chip
        container.addView(chip.row)
        refreshEmpty()
        scrollToBottom()
    }

    fun finishTool(callId: String, result: String, success: Boolean) {
        val chip = chips.remove(callId) ?: return
        chip.text.text = "${chip.name}: $result"
        Clay.apply(chip.surface, if (success) chipOk else chipFail, 20f, 5f)
        refreshEmpty()
        scrollToBottom()
    }

    fun clear(onDone: () -> Unit = {}) {
        repository.clear {
            clearView()
            onDone()
        }
    }

    /** Clears the visible conversation after the saved history was wiped elsewhere. */
    fun clearView() {
        container.removeAllViews()
        chips.clear()
        draftUserRow = null
        draftUserText = null
        draftModelRow = null
        draftModelText = null
        refreshEmpty()
    }

    fun isEmpty(): Boolean = container.childCount == 0

    private fun addMessage(message: ChatMessage, animate: Boolean) {
        if (message.text.isBlank()) return
        val pair = createBubble(
            text = message.text,
            role = message.role,
            label = if (message.role == ChatRole.USER) {
                activity.getString(com.aura.live.R.string.you)
            } else {
                assistantName().uppercase()
            },
            animate = animate
        )
        container.addView(pair.first)
    }

    private fun createBubble(
        text: String,
        role: ChatRole,
        label: String,
        animate: Boolean
    ): Pair<LinearLayout, TextView> {
        val width = activity.resources.displayMetrics.widthPixels
        val maxWidth = (width * 0.78f).toInt()

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (role == ChatRole.USER) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(activity, 4f)
                bottomMargin = Ui.dp(activity, 4f)
            }
        }

        val bubble = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ui.dp(activity, 14f),
                Ui.dp(activity, 10f),
                Ui.dp(activity, 14f),
                Ui.dp(activity, 11f)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        Clay.apply(bubble, if (role == ChatRole.USER) userColor else modelColor, 24f, 6f)

        val labelView = TextView(activity).apply {
            this.text = label
            textSize = 9f * textScale
            letterSpacing = 0.12f
            setTextColor(muted)
            tag = "weight:800"
        }
        Typefaces.apply(labelView)
        bubble.addView(labelView)

        val body = TextView(activity).apply {
            this.text = text
            textSize = 14f * textScale
            setTextColor(slate)
            setLineSpacing(0f, 1.18f)
            this.maxWidth = maxWidth - Ui.dp(activity, 28f)
            tag = "weight:500"
        }
        Typefaces.apply(body)
        bubble.addView(body)

        row.addView(bubble)

        if (animate) {
            row.alpha = 0f
            row.translationY = Ui.dp(activity, 10f).toFloat()
            row.animate().alpha(1f).translationY(0f).setDuration(220L).start()
        }
        return row to body
    }

    private fun buildChip(name: String, text: String, color: Int): Chip {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = Ui.dp(activity, 6f)
                bottomMargin = Ui.dp(activity, 6f)
            }
        }
        val chip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(
                Ui.dp(activity, 12f),
                Ui.dp(activity, 7f),
                Ui.dp(activity, 12f),
                Ui.dp(activity, 7f)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        Clay.apply(chip, color, 20f, 5f)
        val label = TextView(activity).apply {
            this.text = text
            textSize = 11f * textScale
            setTextColor(slate)
            maxWidth = (activity.resources.displayMetrics.widthPixels * 0.78f).toInt()
            tag = "weight:600"
        }
        Typefaces.apply(label)
        chip.addView(label)
        row.addView(chip)
        return Chip(row, chip, label, name)
    }

    private fun hideDraft(row: LinearLayout?, text: TextView?) {
        row?.visibility = View.GONE
        text?.text = ""
    }

    private fun refreshEmpty() {
        empty.visibility = if (container.childCount == 0) View.VISIBLE else View.GONE
    }

    private fun scrollToBottom() {
        scroll.post {
            scroll.fullScroll(View.FOCUS_DOWN)
        }
    }
}
