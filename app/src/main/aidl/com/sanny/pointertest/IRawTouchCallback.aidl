package com.sanny.pointertest;

oneway interface IRawTouchCallback {
    void onMouseClick(int button);
    void onMouseDragLog(int button, boolean started, float totalDx, float totalDy);
    void onMouseWheel(float vScroll);
    void onRawTouchStopped(String reason);
}
