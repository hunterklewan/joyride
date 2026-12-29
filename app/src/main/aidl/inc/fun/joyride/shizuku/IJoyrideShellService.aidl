package inc.fun.joyride.shizuku;

import android.os.ParcelFileDescriptor;

interface IJoyrideShellService {
    void destroy() = 16777114;
    String ping() = 1;
    ParcelFileDescriptor captureScreenPngPipe() = 2;
    boolean injectTap(int x, int y) = 3;
    boolean injectSwipe(int x1, int y1, int x2, int y2, int durationMs) = 4;
    boolean injectKeyEvent(int keyCode) = 5;
    boolean injectKeyCombination(int metaKeyCode, int keyCode) = 6;
    boolean injectAsciiText(String text) = 7;
    String runAllowedCommand(in String[] args, int timeoutMs) = 8;
    String grantAllOwnPermissions() = 9;
    boolean injectMotionEvent(String action, int x, int y) = 10;
    ParcelFileDescriptor captureScreenI420Pipe(int width, int height) = 11;
}
