package com.sanny.pointertest;

import com.sanny.pointertest.IRawTouchCallback;

interface IControllerUhidService {
    void destroy() = 16777114;
    boolean openKeyboard() = 1;
    boolean sendKeyReport(int modifierMask, in byte[] keyCodes) = 2;
    void closeKeyboard() = 3;
    String getLastError() = 4;
    boolean openMouse() = 5;
    boolean sendMouseReport(int buttonsMask, int dx, int dy, int wheel) = 6;
    void closeMouse() = 7;
    String getMouseDebugInfo() = 8;
    boolean startRawTouchMouse(IRawTouchCallback callback) = 9;
    void stopRawTouchMouse() = 10;
    void updateTouchConfig(int screenWidth, int screenHeight, int rotation, float sensitivity, int clickModeOrdinal, boolean routingActive, in int[] excludedRectsFlat) = 11;
    void setControllerMouseButtonsMask(int mask) = 12;
    String getRawTouchDebugInfo() = 13;
}
