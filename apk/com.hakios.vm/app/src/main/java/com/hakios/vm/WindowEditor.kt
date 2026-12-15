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
            if (WindowEdit.valid(next)) null else dest.subSequence(from, to)
        })
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                if (updating || session == 0) return
                val edit = WindowEdit(session, s.toString())
                pending = edit
                inputs.offer(edit)
            }
        })
        setOnEditorActionListener { _, action, event ->
            if (action != EditorInfo.IME_ACTION_DONE && event?.keyCode != KeyEvent.KEYCODE_ENTER) {
                return@setOnEditorActionListener false
            }
            if (session != 0 && (event == null || event.action == KeyEvent.ACTION_DOWN)) {
                inputs.offer(WindowDone(session))
            }
            true
        }
    }

    fun sync(field: WindowField?, input: WindowInput?) {
        val id = field?.session ?: 0
        val switched = id != session
        if (switched || pending === input) pending = null
        if (pending != null) return
        session = id
        if (field == null && !switched) return
        val value = field?.value.orEmpty()
        if (switched || text.toString() != value) {
            updating = true
            try {
                setText(value)
                setSelection(length())
            } finally {
                updating = false
            }
        }
        if (field == null) {
            keyboard.hideSoftInputFromWindow(windowToken, 0)
            clearFocus()
            visibility = GONE
        } else if (switched || input is WindowTap || input is WindowDone) {
            visibility = VISIBLE
            requestFocus()
            if (switched) keyboard.restartInput(this)
            post {
                if (session == id && isAttachedToWindow) keyboard.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }
}
