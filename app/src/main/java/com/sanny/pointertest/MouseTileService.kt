package com.sanny.pointertest

class MouseTileService : BasePointerTileService() {
    override val tileMode: PointerMode = PointerMode.MOUSE
    override val tileLogName: String = "Mouse"
    override val labelResId: Int = R.string.tile_pointer_mouse_label
    override val iconResId: Int = R.drawable.ic_tile_pointer_mouse
}
