package com.sanny.pointertest

class NormalTileService : BasePointerTileService() {
    override val tileMode: PointerMode = PointerMode.NORMAL
    override val tileLogName: String = "Biasa"
    override val labelResId: Int = R.string.tile_pointer_normal_label
    override val iconResId: Int = R.drawable.ic_tile_pointer_normal
}
