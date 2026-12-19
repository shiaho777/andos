package com.hakios.vm

import android.content.Context
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText

internal class WindowEditor(context: Context, private val inputs: WindowInputs) : EditText(context) {
    private val keyboard = context.getSystemService(InputMethodManager::class.java)
    private var session = 0
    private var pending: WindowEdit? = null
    private var updating = false
    private var multiline = false
    private var traits = -1

    init {
        visibility = GONE
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        isSaveEnabled = false
        setTextColor(0xff193b39.toInt())
        setBackgroundColor(0xfff0faf7.toInt())
        val padding = (16 * resources.displayMetrics.density).toInt()
        setPadding(padding, 0, padding, 0)
        filters = arrayOf(InputFilter { source, start, end, dest, from, to ->
            val next = dest.toString().replaceRange(from, to, source.subSequence(start, end))
            if (WindowEdit.valid(next, multiline)) null else dest.subSequence(from, to)
        })
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                publishEdit()
            }
        })
        setOnEditorActionListener { _, action, event ->
            if (multiline || (action != (imeOptions and EditorInfo.IME_MASK_ACTION) &&
                    event?.keyCode != KeyEvent.KEYCODE_ENTER)) {
                return@setOnEditorActionListener false
            }
            if (session != 0 && (event == null || event.action == KeyEvent.ACTION_DOWN)) {
                inputs.offer(WindowDone(session))
            }
            true
        }
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        publishEdit()
    }

    private fun publishEdit() {
        if (updating || session == 0) return
        val value = text.toString()
        val start = minOf(selectionStart, selectionEnd)
        val end = maxOf(selectionStart, selectionEnd)
        if (!WindowEdit.boundary(value, start) || !WindowEdit.boundary(value, end) ||
            !WindowEdit.valid(value, multiline)) return
        val edit = WindowEdit(session, value, multiline, start, end)
        pending = edit
        inputs.offer(edit)
    }

    fun finish() {
        if (session != 0) inputs.offer(WindowDone(session))
    }

    private fun configure(field: WindowField) {
        multiline = field.multiline
        isSingleLine = !multiline
        maxLines = if (multiline) 4 else 1
        val text = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setRawInputType(if (multiline) text or InputType.TYPE_TEXT_FLAG_MULTI_LINE else when (field.keyboard) {
            2 -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL
            3, 10 -> text or InputType.TYPE_TEXT_VARIATION_URI
            4, 11 -> InputType.TYPE_CLASS_NUMBER
            5 -> InputType.TYPE_CLASS_PHONE
            6 -> text or InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            7 -> text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            8 -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            else -> text
        })
        val action = if (multiline) EditorInfo.IME_ACTION_NONE else when (field.action) {
            1, 3, 5 -> EditorInfo.IME_ACTION_GO
            2, 6, 8 -> EditorInfo.IME_ACTION_SEARCH
            4, 11 -> EditorInfo.IME_ACTION_NEXT
            7 -> EditorInfo.IME_ACTION_SEND
            else -> EditorInfo.IME_ACTION_DONE
        }
        imeOptions = action or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }

    fun sync(field: WindowField?, input: WindowInput?) {
        val id = field?.session ?: 0
        val switched = id != session
        if (switched || pending === input) pending = null
        if (pending != null) return
        session = id
        if (field == null && !switched) return
        val value = field?.value.orEmpty()
        val flags = if (field == null) -1 else field.action * 32 + field.keyboard * 2 + if (field.multiline) 1 else 0
        val reconfigure = switched || flags != traits
        traits = flags
        val start = field?.start ?: 0
        val end = field?.end ?: 0
        val replace = reconfigure || text.toString() != value
        if (replace || minOf(selectionStart, selectionEnd) != start || maxOf(selectionStart, selectionEnd) != end) {
            updating = true
            try {
                if (field != null && reconfigure) configure(field)
                if (replace) setText(value)
                setSelection(start, end)
            } finally {
                updating = false
            }
        }
        if (field == null) {
            keyboard.hideSoftInputFromWindow(windowToken, 0)
            clearFocus()
            visibility = GONE
        } else if (reconfigure || input is WindowTap || input is WindowDone) {
            visibility = VISIBLE
            requestFocus()
            if (reconfigure) keyboard.restartInput(this)
            post {
                if (session == id && isAttachedToWindow) keyboard.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }
}
