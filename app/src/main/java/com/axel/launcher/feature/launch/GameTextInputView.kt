package com.axel.launcher.feature.launch

import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import com.axel.launcher.feature.launch.nativebridge.NativeBridge

/**
 * EditText tak terlihat untuk menangkap ketikan keyboard virtual Android dan
 * meneruskannya ke Minecraft lewat [NativeBridge] (pola yang sama dengan
 * TouchCharInput milik PojavLauncher):
 *  - Teks selalu berisi filler spasi; karakter baru dikirim sebagai CHAR
 *    (UTF-16 code unit), penghapusan dikirim sebagai Backspace GLFW (259).
 *  - Enter (tombol aksi IME) mengirim Enter GLFW (257) lalu menutup keyboard.
 *  - Back saat keyboard tampil hanya menutup keyboard, tidak keluar game.
 *  - Kehilangan fokus (mis. pindah ke kolom lain) otomatis menutup keyboard.
 */
class GameTextInputView(context: Context) : EditText(context) {
    /** Dipanggil saat keyboard virtual aktif/nonaktif (untuk sorotan tombol). */
    var onActiveChanged: ((Boolean) -> Unit)? = null
    private val filler = " ".repeat(30)
    private var updatingText = false
    private var active = false

    init {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        setSingleLine(true)
        isCursorVisible = false
        setTextColor(Color.TRANSPARENT)
        setHighlightColor(Color.TRANSPARENT)
        setBackgroundColor(Color.TRANSPARENT)
        isFocusable = true
        isFocusableInTouchMode = true
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, after: Int) {
                if (updatingText) return
                val text = s ?: return
                // Karakter dihapus -> Backspace (key down + char '\b' + key up).
                repeat(before) {
                    NativeBridge.sendInput(NativeBridge.InputEvent.KEY_DOWN, GLFW_BACKSPACE.toFloat(), 0f, 0f)
                    NativeBridge.sendInput(NativeBridge.InputEvent.TYPE_CHAR, '\b'.code.toFloat(), 0f, 0f)
                    NativeBridge.sendInput(NativeBridge.InputEvent.KEY_UP, GLFW_BACKSPACE.toFloat(), 0f, 0f)
                }
                // Karakter baru -> event CHAR.
                val end = (start + after).coerceAtMost(text.length)
                for (i in start.coerceAtLeast(0) until end) {
                    NativeBridge.sendInput(NativeBridge.InputEvent.TYPE_CHAR, text[i].code.toFloat(), 0f, 0f)
                }
            }

            override fun afterTextChanged(s: Editable?) {
                if (updatingText) return
                // Filler yang terhapus diisi ulang agar backspace berikutnya
                // tetap terdeteksi sebagai penghapusan teks game.
                if (s == null || s.length < filler.length) fillFiller()
            }
        })
        setOnEditorActionListener { _, _, _ ->
            if (active) {
                sendEnter()
                fillFiller()
                disableInput()
            }
            true
        }
        setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && active) disableInput()
        }
        fillFiller()
        visibility = GONE
        isEnabled = false
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus && active) disableInput()
    }

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && active) {
            disableInput()
            return true
        }
        return super.onKeyPreIme(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (active) {
                sendEnter()
                fillFiller()
                disableInput()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Toggle keyboard virtual: tampilkan + fokus, atau sembunyikan. */
    fun toggleInput() {
        if (active) disableInput() else enableInput()
    }

    /** Tampilkan keyboard virtual dan minta ketikan dikirim ke game. */
    fun enableInput() {
        if (active) return
        active = true
        fillFiller()
        isEnabled = true
        visibility = VISIBLE
        requestFocus()
        onActiveChanged?.invoke(true)
        post {
            if (!active) return@post
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** Sembunyikan keyboard virtual dan lepaskan fokus input. */
    fun disableInput() {
        if (!active) return
        active = false
        fillFiller()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        runCatching { imm?.hideSoftInputFromWindow(windowToken, 0) }
        clearFocus()
        visibility = GONE
        isEnabled = false
        onActiveChanged?.invoke(false)
    }

    private fun fillFiller() {
        updatingText = true
        runCatching {
            val e = text ?: return@runCatching
            e.clear()
            e.append(filler)
            Selection.setSelection(e, filler.length)
        }
        updatingText = false
    }

    private fun sendEnter() {
        NativeBridge.sendInput(NativeBridge.InputEvent.KEY_DOWN, GLFW_ENTER.toFloat(), 0f, 0f)
        NativeBridge.sendInput(NativeBridge.InputEvent.KEY_UP, GLFW_ENTER.toFloat(), 0f, 0f)
    }

    private companion object {
        const val GLFW_BACKSPACE = 259
        const val GLFW_ENTER = 257
    }
}
