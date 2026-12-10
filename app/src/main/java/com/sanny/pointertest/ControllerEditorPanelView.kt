package com.sanny.pointertest

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import com.google.android.material.card.MaterialCardView

/**
 * Membangun panel toolbar Mode Edit dan panel pengaturan tombol di atas overlay
 * sehingga pengguna bisa menambah, menghapus, mengubah fungsi, ukuran, dan transparansi
 * langsung di atas layar game.
 */
object ControllerEditorPanelView {

    @SuppressLint("ClickableViewAccessibility")
    fun createToolbarView(
        baseContext: Context,
        onAddClicked: () -> Unit,
        onConfigClicked: () -> Unit,
        onDeleteClicked: () -> Unit,
        onDoneClicked: () -> Unit,
        onDragToolbar: (Float, Float) -> Unit
    ): Pair<View, (Boolean) -> Unit> {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(6).toFloat()
            setCardBackgroundColor(Color.parseColor("#EE1C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }

        val dragHandle = TextView(ctx).apply {
            text = "⋮⋮"
            setTextColor(Color.parseColor("#AAFFFFFF"))
            textSize = 16f
            setPadding(dp(6), dp(8), dp(8), dp(8))
        }
        var lastX = 0f
        var lastY = 0f
        dragHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastX
                    val dy = event.rawY - lastY
                    lastX = event.rawX
                    lastY = event.rawY
                    onDragToolbar(dx, dy)
                    true
                }
                else -> true
            }
        }
        row.addView(dragHandle)

        fun makeActionBtn(label: String, bgHex: String, onClick: () -> Unit): Button {
            return Button(ctx).apply {
                text = label
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(38)
                minimumHeight = dp(38)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor(bgHex))
                }
                setOnClickListener { onClick() }
            }
        }

        val btnAdd = makeActionBtn("+ Tambah", "#3E91FF", onAddClicked)
        val btnConfig = makeActionBtn("Atur", "#2C2C2E", onConfigClicked)
        val btnDelete = makeActionBtn("Hapus", "#B91C1C", onDeleteClicked)
        val btnDone = makeActionBtn("Selesai", "#15803D", onDoneClicked)

        val btnMargin = dp(4)
        for (b in listOf(btnAdd, btnConfig, btnDelete, btnDone)) {
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = btnMargin
                marginEnd = btnMargin
            }
            row.addView(b, lp)
        }

        card.addView(row)

        val updateSelectionState: (Boolean) -> Unit = { hasSelection ->
            btnConfig.isEnabled = hasSelection
            btnConfig.alpha = if (hasSelection) 1f else 0.45f
            btnDelete.isEnabled = hasSelection
            btnDelete.alpha = if (hasSelection) 1f else 0.45f
        }
        updateSelectionState(false)

        return Pair(card, updateSelectionState)
    }

    fun createButtonConfigPanel(
        baseContext: Context,
        initialConfig: ControllerButtonConfig,
        onConfigChanged: (ControllerButtonConfig) -> Unit,
        onDelete: (String) -> Unit,
        onClose: () -> Unit
    ): View {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        var working = initialConfig
        var isBinding = true

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#F51C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val scroll = ScrollView(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val tvHeader = TextView(ctx).apply {
            text = "Atur Tombol: ${working.label}"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
        }
        root.addView(tvHeader)

        fun updateAndNotify(updated: ControllerButtonConfig) {
            val autoLabel = ControllerKeyCatalog.buildDefaultLabel(
                updated.actionType,
                updated.keyCode,
                updated.useCtrl,
                updated.useShift,
                updated.useAlt
            )
            working = updated.copy(label = autoLabel)
            tvHeader.text = "Atur Tombol: ${working.label}"
            onConfigChanged(working)
        }

        // Tipe aksi: Keyboard / Klik Kiri / Klik Kanan
        val tvTypeLabel = TextView(ctx).apply {
            text = "Fungsi Tombol"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }
        root.addView(tvTypeLabel)

        val typeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val typeButtons = mutableMapOf<ControllerActionType, Button>()
        val keyboardSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun refreshTypeHighlight() {
            for ((t, b) in typeButtons) {
                val active = (t == working.actionType)
                b.background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(if (active) "#3E91FF" else "#2C2C2E"))
                }
            }
            keyboardSection.visibility =
                if (working.actionType == ControllerActionType.KEYBOARD) View.VISIBLE else View.GONE
        }

        val types = listOf(
            ControllerActionType.KEYBOARD to "Keyboard",
            ControllerActionType.MOUSE_LEFT to "Klik Kiri",
            ControllerActionType.MOUSE_RIGHT to "Klik Kanan"
        )
        for ((type, title) in types) {
            val btn = Button(ctx).apply {
                text = title
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minHeight = dp(38)
                minimumHeight = dp(38)
                setOnClickListener {
                    if (!isBinding && working.actionType != type) {
                        updateAndNotify(working.copy(actionType = type))
                        refreshTypeHighlight()
                    }
                }
            }
            typeButtons[type] = btn
            typeRow.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
            )
        }
        root.addView(typeRow)

        // Bagian Keyboard (Modifier + Tombol Utama)
        val modLabel = TextView(ctx).apply {
            text = "Kombinasi Modifier (opsional)"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(10), 0, dp(2))
        }
        keyboardSection.addView(modLabel)

        val modRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cbCtrl = CheckBox(ctx).apply {
            text = "Ctrl"
            setTextColor(Color.WHITE)
            isChecked = working.useCtrl
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) updateAndNotify(working.copy(useCtrl = checked))
            }
        }
        val cbShift = CheckBox(ctx).apply {
            text = "Shift"
            setTextColor(Color.WHITE)
            isChecked = working.useShift
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) updateAndNotify(working.copy(useShift = checked))
            }
        }
        val cbAlt = CheckBox(ctx).apply {
            text = "Alt"
            setTextColor(Color.WHITE)
            isChecked = working.useAlt
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) updateAndNotify(working.copy(useAlt = checked))
            }
        }
        modRow.addView(cbCtrl)
        modRow.addView(cbShift)
        modRow.addView(cbAlt)
        keyboardSection.addView(modRow)

        val keyLabel = TextView(ctx).apply {
            text = "Tombol Keyboard"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(6), 0, dp(4))
        }
        keyboardSection.addView(keyLabel)

        val keyNames = ControllerKeyCatalog.allKeys.map { it.label }
        val spinner = Spinner(ctx).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
            }
            val adapter = object : ArrayAdapter<String>(
                ctx,
                android.R.layout.simple_spinner_item,
                keyNames
            ) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent) as TextView
                    v.setTextColor(Color.WHITE)
                    v.textSize = 13f
                    v.setPadding(dp(10), dp(8), dp(10), dp(8))
                    return v
                }

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getDropDownView(position, convertView, parent) as TextView
                    v.setTextColor(Color.WHITE)
                    v.setBackgroundColor(Color.parseColor("#242428"))
                    v.textSize = 14f
                    v.setPadding(dp(12), dp(10), dp(12), dp(10))
                    return v
                }
            }
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            this.adapter = adapter
            setSelection(ControllerKeyCatalog.indexOfKeyCode(working.keyCode))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (isBinding) return
                    val chosen = ControllerKeyCatalog.allKeys.getOrNull(pos) ?: return
                    if (chosen.androidKeyCode != working.keyCode) {
                        updateAndNotify(working.copy(keyCode = chosen.androidKeyCode))
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        keyboardSection.addView(
            spinner,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42))
        )
        root.addView(keyboardSection)
        refreshTypeHighlight()

        // Slider Ukuran
        val tvSize = TextView(ctx).apply {
            text = "Ukuran: ${working.sizeDp} dp"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(0, dp(10), 0, dp(2))
        }
        root.addView(tvSize)

        val seekSize = SeekBar(ctx).apply {
            max = ControllerButtonConfig.MAX_SIZE_DP - ControllerButtonConfig.MIN_SIZE_DP
            progress = (working.sizeDp - ControllerButtonConfig.MIN_SIZE_DP).coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    if (!fromUser || isBinding) return
                    val newSize = ControllerButtonConfig.MIN_SIZE_DP + prog
                    tvSize.text = "Ukuran: $newSize dp"
                    working = working.copy(sizeDp = newSize)
                    onConfigChanged(working)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(seekSize)

        // Slider Transparansi
        val tvAlpha = TextView(ctx).apply {
            text = "Transparansi (Opasitas): ${working.alphaPercent}%"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(0, dp(8), 0, dp(2))
        }
        root.addView(tvAlpha)

        val seekAlpha = SeekBar(ctx).apply {
            max = ControllerButtonConfig.MAX_ALPHA_PERCENT - ControllerButtonConfig.MIN_ALPHA_PERCENT
            progress = (working.alphaPercent - ControllerButtonConfig.MIN_ALPHA_PERCENT).coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    if (!fromUser || isBinding) return
                    val newAlpha = ControllerButtonConfig.MIN_ALPHA_PERCENT + prog
                    tvAlpha.text = "Transparansi (Opasitas): $newAlpha%"
                    working = working.copy(alphaPercent = newAlpha)
                    onConfigChanged(working)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(seekAlpha)

        // Tombol Bawah: Hapus & Tutup
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val btnDelete = Button(ctx).apply {
            text = "Hapus Tombol"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#B91C1C"))
            }
            setOnClickListener { onDelete(working.id) }
        }
        val btnClose = Button(ctx).apply {
            text = "Tutup"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#3E91FF"))
            }
            setOnClickListener { onClose() }
        }
        footer.addView(
            btnDelete,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) }
        )
        footer.addView(
            btnClose,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(6) }
        )
        root.addView(footer)

        scroll.addView(root)
        card.addView(scroll)
        isBinding = false
        return card
    }
}
