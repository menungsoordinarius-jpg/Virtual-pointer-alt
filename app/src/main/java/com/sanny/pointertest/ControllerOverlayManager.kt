package com.sanny.pointertest

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import java.util.UUID

class ControllerOverlayManager(
    private val context: Context,
    private val dispatcher: ControllerInputDispatcher
) {

    private data class AttachedButton(
        val view: ControllerButtonView,
        val lp: WindowManager.LayoutParams,
        val wm: WindowManager
    )

    private val attachedButtons = LinkedHashMap<String, AttachedButton>()
    private var toolbarView: View? = null
    private var toolbarLp: WindowManager.LayoutParams? = null
    private var toolbarWm: WindowManager? = null
    private var toolbarSelectionUpdater: ((Boolean) -> Unit)? = null

    private var configPanelView: View? = null
    private var configPanelWm: WindowManager? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var isEditMode = false
    private var isShown = false
    private var selectedButtonId: String? = null

    fun updateScreenSize(width: Int, height: Int) {
        screenWidth = width.coerceAtLeast(1)
        screenHeight = height.coerceAtLeast(1)
        dispatcher.updateScreenSize(screenWidth, screenHeight)
        if (isShown) {
            syncButtons(ControllerConfigStore.ensureLoaded(context))
            clampToolbarPosition()
        }
    }

    fun show(editMode: Boolean) {
        isEditMode = editMode
        isShown = true
        if (!editMode) {
            closeConfigPanel()
            selectedButtonId = null
        }
        val list = ControllerConfigStore.ensureLoaded(context)
        syncButtons(list)
        if (editMode) {
            attachToolbarIfNeeded()
        } else {
            removeToolbar()
        }
    }

    fun hideAll() {
        isShown = false
        isEditMode = false
        selectedButtonId = null
        closeConfigPanel()
        removeToolbar()
        removeAllButtonViews()
        ControllerStateController.setControllerButtonRects(emptyList())
    }

    fun reattachOverlaysToFront() {
        if (!isShown) return
        val wasConfigOpenForId = if (configPanelView != null) selectedButtonId else null
        closeConfigPanel()
        removeToolbar()
        removeAllButtonViews()
        syncButtons(ControllerConfigStore.ensureLoaded(context))
        if (isEditMode) {
            attachToolbarIfNeeded()
            if (wasConfigOpenForId != null) {
                val btn = ControllerConfigStore.ensureLoaded(context).firstOrNull { it.id == wasConfigOpenForId }
                if (btn != null) {
                    openConfigPanel(btn)
                }
            }
        }
    }

    fun onButtonsChanged(list: List<ControllerButtonConfig>) {
        if (!isShown) return
        syncButtons(list)
    }

    private fun resolveTarget(): Pair<WindowManager?, Int> {
        val accService = if (KeyboardAccessibilityService.isConnected.value) {
            KeyboardAccessibilityService.instance
        } else {
            null
        }
        val accWm = accService?.getSystemService(WindowManager::class.java)
        if (accWm != null) {
            return Pair(accWm, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        }
        val appWm = context.getSystemService(WindowManager::class.java)
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return Pair(appWm, flag)
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
    }

    private fun syncButtons(list: List<ControllerButtonConfig>) {
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val desiredIds = list.map { it.id }.toSet()
        val toRemove = attachedButtons.keys.filter { it !in desiredIds }
        for (id in toRemove) {
            attachedButtons.remove(id)?.let { attached ->
                dispatcher.onButtonReleased(id)
                try {
                    attached.wm.removeView(attached.view)
                } catch (_: Throwable) {}
            }
        }

        if (selectedButtonId != null && selectedButtonId !in desiredIds) {
            selectedButtonId = null
            closeConfigPanel()
        }

        for (cfg in list) {
            val sizePx = dpToPx(cfg.sizeDp)
            val maxX = (screenWidth - sizePx).coerceAtLeast(0)
            val maxY = (screenHeight - sizePx).coerceAtLeast(0)
            val targetX = (cfg.xRatio * maxX).toInt().coerceIn(0, maxX)
            val targetY = (cfg.yRatio * maxY).toInt().coerceIn(0, maxY)
            val isSelected = isEditMode && (cfg.id == selectedButtonId)

            val existing = attachedButtons[cfg.id]
            if (existing != null && existing.wm === wm && existing.lp.type == layoutFlag) {
                existing.view.updateConfig(cfg, isEditMode, isSelected)
                if (existing.lp.width != sizePx ||
                    existing.lp.height != sizePx ||
                    existing.lp.x != targetX ||
                    existing.lp.y != targetY
                ) {
                    existing.lp.width = sizePx
                    existing.lp.height = sizePx
                    existing.lp.x = targetX
                    existing.lp.y = targetY
                    try {
                        existing.wm.updateViewLayout(existing.view, existing.lp)
                    } catch (_: Throwable) {}
                }
            } else {
                if (existing != null) {
                    try {
                        existing.wm.removeView(existing.view)
                    } catch (_: Throwable) {}
                    attachedButtons.remove(cfg.id)
                }

                val view = createButtonView(cfg, isSelected)
                val lp = WindowManager.LayoutParams(
                    sizePx,
                    sizePx,
                    layoutFlag,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = targetX
                    y = targetY
                }
                try {
                    wm.addView(view, lp)
                    attachedButtons[cfg.id] = AttachedButton(view, lp, wm)
                } catch (t: Throwable) {
                    Logger.log("Controller", "Gagal memasang tombol ${cfg.label}: ${t.message}")
                }
            }
        }

        toolbarSelectionUpdater?.invoke(selectedButtonId != null)
        publishButtonRects()
    }

    private fun publishButtonRects() {
        if (!isShown || isEditMode) {
            ControllerStateController.setControllerButtonRects(emptyList())
            return
        }
        val rects = ArrayList<Rect>(attachedButtons.size)
        for (attached in attachedButtons.values) {
            val lp = attached.lp
            rects.add(Rect(lp.x, lp.y, lp.x + lp.width, lp.y + lp.height))
        }
        ControllerStateController.setControllerButtonRects(rects)
    }

    private fun createButtonView(
        cfg: ControllerButtonConfig,
        isSelected: Boolean
    ): ControllerButtonView {
        return ControllerButtonView(context, cfg).apply {
            updateConfig(cfg, isEditMode, isSelected)
            onPlayPress = { pressedConfig ->
                dispatcher.onButtonPressed(pressedConfig)
            }
            onPlayRelease = { buttonId ->
                dispatcher.onButtonReleased(buttonId)
            }
            onEditTap = { tappedConfig ->
                val wasAlreadySelected = (selectedButtonId == tappedConfig.id)
                selectedButtonId = tappedConfig.id
                refreshButtonSelectionVisuals()
                toolbarSelectionUpdater?.invoke(true)
                if (wasAlreadySelected || configPanelView != null) {
                    openConfigPanel(tappedConfig)
                }
            }
            onEditDragMove = { buttonId, dx, dy ->
                val attached = attachedButtons[buttonId]
                if (attached != null) {
                    val maxX = (screenWidth - attached.lp.width).coerceAtLeast(0)
                    val maxY = (screenHeight - attached.lp.height).coerceAtLeast(0)
                    attached.lp.x = (attached.lp.x + dx.toInt()).coerceIn(0, maxX)
                    attached.lp.y = (attached.lp.y + dy.toInt()).coerceIn(0, maxY)
                    try {
                        attached.wm.updateViewLayout(attached.view, attached.lp)
                    } catch (_: Throwable) {}
                }
            }
            onEditDragEnd = { buttonId ->
                val attached = attachedButtons[buttonId]
                if (attached != null) {
                    val maxX = (screenWidth - attached.lp.width).coerceAtLeast(1)
                    val maxY = (screenHeight - attached.lp.height).coerceAtLeast(1)
                    val newXRatio = (attached.lp.x.toFloat() / maxX.toFloat()).coerceIn(0f, 1f)
                    val newYRatio = (attached.lp.y.toFloat() / maxY.toFloat()).coerceIn(0f, 1f)
                    selectedButtonId = buttonId
                    ControllerConfigStore.moveButton(context, buttonId, newXRatio, newYRatio)
                    toolbarSelectionUpdater?.invoke(true)
                }
            }
        }
    }

    private fun refreshButtonSelectionVisuals() {
        for ((id, attached) in attachedButtons) {
            attached.view.updateConfig(
                attached.view.config,
                isEditMode,
                isEditMode && id == selectedButtonId
            )
        }
    }

    private fun attachToolbarIfNeeded() {
        if (toolbarView != null) {
            toolbarSelectionUpdater?.invoke(selectedButtonId != null)
            return
        }
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val (view, selectionUpdater) = ControllerEditorPanelView.createToolbarView(
            baseContext = context,
            onAddClicked = {
                val newConfig = ControllerButtonConfig(
                    id = UUID.randomUUID().toString(),
                    label = "W",
                    xRatio = 0.5f,
                    yRatio = 0.5f,
                    sizeDp = ControllerButtonConfig.DEFAULT_SIZE_DP,
                    alphaPercent = ControllerButtonConfig.DEFAULT_ALPHA_PERCENT,
                    actionType = ControllerActionType.KEYBOARD,
                    keyCode = KeyEvent.KEYCODE_W
                )
                selectedButtonId = newConfig.id
                ControllerConfigStore.addButton(context, newConfig)
                openConfigPanel(newConfig)
            },
            onConfigClicked = {
                val id = selectedButtonId ?: return@createToolbarView
                val btn = ControllerConfigStore.ensureLoaded(context).firstOrNull { it.id == id }
                    ?: return@createToolbarView
                openConfigPanel(btn)
            },
            onDeleteClicked = {
                val id = selectedButtonId ?: return@createToolbarView
                closeConfigPanel()
                selectedButtonId = null
                ControllerConfigStore.removeButton(context, id)
            },
            onDoneClicked = {
                ControllerService.exitEditMode(context)
            },
            onDragToolbar = { dx, dy ->
                val lp = toolbarLp ?: return@createToolbarView
                val tv = toolbarView ?: return@createToolbarView
                val maxX = (screenWidth - tv.width.coerceAtLeast(dpToPx(240))).coerceAtLeast(0)
                val maxY = (screenHeight - tv.height.coerceAtLeast(dpToPx(52))).coerceAtLeast(0)
                lp.x = (lp.x + dx.toInt()).coerceIn(0, maxX)
                lp.y = (lp.y + dy.toInt()).coerceIn(0, maxY)
                try {
                    toolbarWm?.updateViewLayout(tv, lp)
                } catch (_: Throwable) {}
            }
        )

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenWidth - dpToPx(300)) / 2).coerceAtLeast(dpToPx(8))
            y = dpToPx(24)
        }

        try {
            wm.addView(view, lp)
            toolbarView = view
            toolbarLp = lp
            toolbarWm = wm
            toolbarSelectionUpdater = selectionUpdater
            selectionUpdater(selectedButtonId != null)
        } catch (t: Throwable) {
            Logger.log("Controller", "Gagal memasang toolbar edit: ${t.message}")
        }
    }

    private fun clampToolbarPosition() {
        val lp = toolbarLp ?: return
        val tv = toolbarView ?: return
        val wm = toolbarWm ?: return
        val maxX = (screenWidth - dpToPx(240)).coerceAtLeast(0)
        val maxY = (screenHeight - dpToPx(60)).coerceAtLeast(0)
        lp.x = lp.x.coerceIn(0, maxX)
        lp.y = lp.y.coerceIn(0, maxY)
        try {
            wm.updateViewLayout(tv, lp)
        } catch (_: Throwable) {}
    }

    private fun openConfigPanel(config: ControllerButtonConfig) {
        closeConfigPanel()
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val panel = ControllerEditorPanelView.createButtonConfigPanel(
            baseContext = context,
            initialConfig = config,
            onConfigChanged = { updated ->
                ControllerConfigStore.updateButton(context, updated)
            },
            onDelete = { id ->
                closeConfigPanel()
                selectedButtonId = null
                ControllerConfigStore.removeButton(context, id)
            },
            onClose = {
                closeConfigPanel()
            }
        )

        val panelWidth = dpToPx(310).coerceAtMost((screenWidth * 0.9f).toInt())
        val maxHeight = (screenHeight * 0.72f).toInt().coerceAtLeast(dpToPx(240))

        val lp = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            height = WindowManager.LayoutParams.WRAP_CONTENT
        }

        // Batasi tinggi agar nyaman di layar lanskap game
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(panelWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
        )
        if (panel.measuredHeight > maxHeight) {
            lp.height = maxHeight
        }

        try {
            wm.addView(panel, lp)
            configPanelView = panel
            configPanelWm = wm
        } catch (t: Throwable) {
            Logger.log("Controller", "Gagal membuka panel atur tombol: ${t.message}")
        }
    }

    private fun closeConfigPanel() {
        val view = configPanelView ?: return
        val wm = configPanelWm
        configPanelView = null
        configPanelWm = null
        try {
            wm?.removeView(view)
        } catch (_: Throwable) {}
    }

    private fun removeToolbar() {
        val view = toolbarView ?: return
        val wm = toolbarWm
        toolbarView = null
        toolbarLp = null
        toolbarWm = null
        toolbarSelectionUpdater = null
        try {
            wm?.removeView(view)
        } catch (_: Throwable) {}
    }

    private fun removeAllButtonViews() {
        for ((_, attached) in attachedButtons) {
            try {
                attached.wm.removeView(attached.view)
            } catch (_: Throwable) {}
        }
        attachedButtons.clear()
    }
}
